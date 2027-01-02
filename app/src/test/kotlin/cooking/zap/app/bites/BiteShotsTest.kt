package cooking.zap.app.bites

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/** Same cases as the iPhone's `BiteShotsTests`. */
class BiteShotsTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = File(temp.root, "bite_shots")

    private fun open(account: String = "a", unreadable: String? = null) =
        BiteShots.open(BiteShots.folder(root, account)) { if (it.name == unreadable) null else 4.0 }

    private fun BiteShots.record(words: String, seconds: Double = 4.0) {
        inProgress.writeText(words)
        keep(seconds)
    }

    private val BiteShots.words get() = shots.map { it.file.readText() }

    @Test fun `finished shots are there next time, in order, and one cut off halfway waits for an answer`() {
        val shots = open()
        for (i in 1..11) shots.record("$i", 1.0)
        shots.inProgress.writeText("half")

        val again = open(unreadable = "recording.mp4")
        assertEquals((1..11).map { "$it" }, again.words)
        assertEquals(listOf(again.inProgress), again.unreadable)
        assertTrue(again.hasLeftover)
        again.deleteUnreadable()
        assertTrue(again.unreadable.isEmpty())
        assertFalse(again.hasLeftover)
        assertEquals(11, open().shots.size)
    }

    @Test fun `a finished shot that was never kept is kept next time`() {
        val shots = open()
        shots.record("1")
        shots.record("2")
        shots.inProgress.writeText("locked")

        val again = open(unreadable = "2.mp4")
        assertEquals(listOf("1", "locked"), again.words)
        assertFalse(again.inProgress.exists())
        assertEquals(listOf("1", "2", "locked"), open().words)
    }

    @Test fun `what is left from the shot before is kept first`() {
        val shots = open()
        shots.clear(null)
        assertTrue(shots.shots.isEmpty())
        shots.inProgress.writeText("left")
        shots.clear(4.0)
        assertEquals(listOf("left"), shots.words)
        shots.inProgress.writeText("half")
        shots.clear(null)
        assertEquals(listOf("left"), shots.words)
        assertFalse(shots.inProgress.exists())
    }

    @Test fun `another account sees nothing, and deletes nothing`() {
        open().record("mine")
        val theirs = open("b")
        assertTrue(theirs.shots.isEmpty())
        theirs.deleteAll()
        BiteShots.forget(root, "b")
        BiteShots.forget(root, "")
        assertEquals(1, open().shots.size)
        BiteShots.forget(root, "a")
        assertFalse(BiteShots.isWaiting(BiteShots.folder(root, "a")))
        assertTrue(open().shots.isEmpty())
    }

    @Test fun `the last shot goes, down to none, and then all of them`() {
        val shots = open()
        shots.record("1")
        shots.record("2")
        shots.deleteLast()
        assertEquals(listOf("1"), shots.words)
        shots.deleteLast()
        shots.deleteLast()
        assertTrue(shots.shots.isEmpty())
        assertTrue(open().shots.isEmpty())
        shots.record("3")
        shots.deleteAll()
        assertTrue(shots.shots.isEmpty())
        assertTrue(open().shots.isEmpty())
        // And the next shot has a place.
        shots.record("4")
        assertEquals(listOf("4"), open().words)
    }

    @Test fun `a shot that can't be read is left out, but neither deleted nor written over`() {
        val shots = open()
        shots.record("1")
        shots.record("2")
        val later = open(unreadable = "2.mp4")
        assertEquals(listOf("1"), later.words)
        assertEquals(listOf("2.mp4"), later.unreadable.map { it.name })
        later.record("3")
        val all = open()
        assertEquals(listOf("1", "2", "3"), all.words)
        assertTrue(all.unreadable.isEmpty())
    }

    @Test fun `at least one second, at most fifteen`() {
        val shots = open()
        assertFalse(shots.isLongEnough)
        assertEquals(15.0, shots.left, 0.0)
        shots.record("1", 0.9)
        assertFalse(shots.isLongEnough)
        shots.record("2", 6.6)
        assertTrue(shots.isLongEnough)
        assertFalse(shots.isFull)
        assertEquals(7.5, shots.left, 0.001)
        assertEquals(listOf(6, 50), shots.ends.map { (it * 100).roundToInt() })
        shots.record("3", 7.52)
        assertTrue(shots.isFull)
        assertEquals(0.0, shots.left, 0.0)
        assertEquals(1.0, shots.ends.last(), 0.0)
    }

    @Test fun `waiting is said without opening, and not for the joined file alone`() {
        val folder = BiteShots.folder(root, "a")
        assertFalse(BiteShots.isWaiting(folder))
        val shots = open()
        shots.finished.writeText("joined")
        assertFalse(BiteShots.isWaiting(folder))
        shots.inProgress.writeText("half")
        assertTrue(BiteShots.isWaiting(folder))
        shots.keep(4.0)
        assertTrue(BiteShots.isWaiting(folder))
        shots.deleteAll()
        assertFalse(BiteShots.isWaiting(folder))
    }

    @Test fun `a folder that can't be used is an error, not an empty Bite`() {
        root.mkdirs()
        BiteShots.folder(root, "a").writeText("a file is in the way")
        assertThrows(IOException::class.java) { open() }
        val gone = open("b")
        gone.record("1")
        BiteShots.forget(root, "b")
        assertThrows(IOException::class.java) { gone.keep(4.0) }
    }

    @Test fun `a chosen video takes the place of the one before, and goes with the rest`() {
        val folder = BiteShots.folder(root, "a")
        fun video(words: String) = temp.newFile().also { it.writeText(words) }
        BiteShots.setChosen(video("first"), isQuickTime = true, folder)
        assertTrue(BiteShots.isWaiting(folder))
        BiteShots.setChosen(video("second"), isQuickTime = false, folder)
        assertEquals(listOf("chosen.mp4"), folder.list().orEmpty().toList())
        assertThrows(IOException::class.java) { BiteShots.setChosen(File(temp.root, "gone"), isQuickTime = true, folder) }
        assertEquals("second", BiteShots.chosen(folder)?.readText())
        assertTrue("it isn't a shot", open().shots.isEmpty())
        open().deleteAll()
        assertFalse(BiteShots.isWaiting(folder))
    }
}
