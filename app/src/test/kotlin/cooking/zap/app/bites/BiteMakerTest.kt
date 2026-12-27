package cooking.zap.app.bites

import androidx.camera.core.Preview
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip71
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** A camera that records what the test says. */
internal class MadeUpRig : BiteRig {
    override var onTaken: (Boolean) -> Unit = {}
    override var hasSound = false
    override var recorded = 0.0
    var works = true
    var isOn = false
    /** What ends up in the file: how many seconds, or something that can't be read. */
    var film: String? = "4"
    private var shot: CompletableDeferred<Unit>? = null

    override fun showOn(screen: Preview.SurfaceProvider?) = Unit
    override suspend fun start(back: Boolean, sound: Boolean): Boolean? {
        delay(5)
        if (!works) return null
        hasSound = sound
        isOn = true
        return back
    }
    override suspend fun use(back: Boolean) = works
    override fun stop() {
        isOn = false
    }
    override suspend fun record(to: File, longest: Double) {
        shot = CompletableDeferred()
        recorded = 1.0
        shot?.await()
        film?.let(to::writeText)
    }
    override fun end() {
        shot?.complete(Unit)
    }
}

/** What the camera screens go by. Same cases as the iPhone's `BiteMakerTests`. */
class BiteMakerTest {
    @get:Rule val temp = TemporaryFolder()
    private val folder get() = File(temp.root, "bite")
    private val main = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val rig = MadeUpRig()

    /** Puts shots together when told to, and says which. */
    private val asked = mutableListOf<List<String>>()
    private var fails = false
    private var wait = 0L

    @After fun down() = scope.cancel()

    private fun onMain(test: suspend () -> Unit) = runBlocking { withContext(main) { test() } }

    private fun saved(vararg lengths: Double) {
        folder.mkdirs()
        lengths.forEachIndexed { i, length -> put("$length", "${i + 1}.mp4") }
    }

    private fun put(words: String, name: String) {
        folder.mkdirs()
        File(folder, name).writeText(words)
    }

    private fun maker(room: Long? = 1_000_000_000, slowMs: Long = 60_000, askMs: Long = 60_000, owner: String = "me", found: Int = 0) =
        BiteMaker(
            owner, folder,
            BiteMaker.Parts(
                rig = { rig },
                length = { file -> file.readText().toDoubleOrNull() },
                room = { room },
                // What a made-up video says it is.
                check = { file ->
                    when (file.readText()) {
                        "long" -> throw BiteUpload.Unusable(BiteUpload.Problem.LENGTH)
                        "mov" -> "video/quicktime"
                        else -> "video/mp4"
                    }
                },
                find = { found },
                join = { shots, to ->
                    asked += shots.map { it.file.name }
                    val fails = fails
                    delay(wait)
                    if (fails) throw IOException("made up")
                    to.writeText("clip")
                },
                client = { null },
            ),
            scope, slowMs, askMs,
        )

    private suspend fun opened(room: Long? = 1_000_000_000, slowMs: Long = 60_000, askMs: Long = 60_000, owner: String = "me", found: Int = 0) =
        maker(room, slowMs, askMs, owner, found).also { it.open() }

    private suspend fun until(what: () -> Boolean) {
        repeat(1000) {
            if (what()) return
            delay(5)
        }
        throw AssertionError("never happened")
    }

    private suspend fun BiteMaker.isMade() = until { clip != BiteMaker.Clip.Making }
    private fun files() = folder.list().orEmpty().sorted()
    private val finished get() = BiteMaker.Clip.Ready(File(folder, "bite.mp4"))

    @Test fun `the shots of last time are there, and become one clip`() = onMain {
        saved(4.0, 3.0)
        assertTrue(BiteShots.isWaiting(folder))
        val maker = opened()
        assertEquals(BiteMaker.Screen.CAMERA, maker.screen)
        assertEquals(listOf(4.0, 3.0), maker.shots.map { it.seconds })
        maker.preview()
        assertEquals(BiteMaker.Screen.PREVIEW, maker.screen)
        maker.isMade()
        assertEquals(finished, maker.clip)
        assertEquals(listOf(listOf("1.mp4", "2.mp4")), asked)
    }

    @Test fun `less than a second can't go on`() = onMain {
        saved(0.6)
        val maker = opened()
        maker.preview()
        assertFalse(maker.canGoOn)
        assertEquals(BiteMaker.Screen.CAMERA, maker.screen)
        assertTrue(asked.isEmpty())
    }

    @Test fun `going back keeps every shot, and the next clip has what is left then`() = onMain {
        saved(4.0, 3.0)
        val maker = opened()
        maker.preview()
        maker.isMade()
        maker.back()
        assertEquals(BiteMaker.Screen.CAMERA, maker.screen)
        assertEquals(2, maker.shots.size)
        maker.deleteLastShot()
        maker.deleteLastShot()
        maker.preview()
        assertEquals(BiteMaker.Clip.Making, maker.clip)
        maker.isMade()
        assertEquals(listOf(listOf("1.mp4", "2.mp4"), listOf("1.mp4")), asked)
    }

    @Test fun `only the newest clip counts`() = onMain {
        saved(4.0, 3.0)
        wait = 30_000
        val maker = opened()
        maker.preview()
        until { asked.size == 1 }
        maker.back()
        wait = 0
        maker.preview()
        maker.isMade()
        assertEquals(finished, maker.clip)
        assertEquals(2, asked.size)
    }

    @Test fun `when it fails the shots stay, and it can be tried again`() = onMain {
        saved(4.0)
        fails = true
        val maker = opened()
        maker.preview()
        until { maker.clip == BiteMaker.Clip.Failed }
        assertEquals(1, maker.shots.size)
        fails = false
        maker.make()
        until { maker.clip == finished }
    }

    @Test fun `it says when making the clip takes long`() = onMain {
        saved(4.0)
        wait = 500
        val maker = opened(slowMs = 50)
        maker.preview()
        assertFalse(maker.isSlow)
        until { maker.isSlow && maker.clip == BiteMaker.Clip.Making }
        maker.isMade()
    }

    @Test fun `deleting the last shot takes two taps, soon after each other`() = onMain {
        saved(4.0, 3.0)
        val maker = opened(askMs = 100)
        maker.deleteLastShot()
        assertTrue(maker.isDeleting)
        assertEquals(2, maker.shots.size)
        until { !maker.isDeleting }
        maker.deleteLastShot()
        assertEquals(2, maker.shots.size)
        maker.deleteLastShot()
        assertEquals(listOf(4.0), maker.shots.map { it.seconds })
        assertFalse(maker.isDeleting)
        assertEquals(listOf("1.mp4"), files())
    }

    @Test fun `a full phone is known before a shot`() = onMain {
        // A phone that doesn't say may still record.
        for ((room, full) in listOf(99_000_000L to true, 100_000_000L to false, null to false)) {
            val maker = opened(room = room)
            maker.lookForRoom()
            assertEquals("$room", full, maker.isPhoneFull)
        }
    }

    @Test fun `leaving keeps the shots, and discarding leaves nothing`() = onMain {
        saved(4.0, 3.0)
        val first = opened()
        assertTrue(first.close())
        assertFalse(first.close())
        assertTrue(BiteShots.isWaiting(folder))

        val second = opened()
        second.preview()
        second.isMade()
        assertTrue(second.discard())
        assertEquals(emptyList<String>(), files())
    }

    @Test fun `a folder that can't be made is said, and can be tried again`() = onMain {
        // A file where the folder has to be.
        folder.writeText("x")
        val maker = opened()
        assertEquals(BiteMaker.Screen.UNREAD, maker.screen)
        assertFalse(maker.canDiscardUnread)
        folder.delete()
        maker.open()
        assertEquals(BiteMaker.Screen.CAMERA, maker.screen)
    }

    // A chosen video

    private val video = BiteDraft.Video("https://v.example/a.mp4", "video/mp4", 900, 12.0)

    private fun pick(words: String) = temp.newFile().also { it.writeText(words) }

    private fun keep(draft: BiteDraft) {
        folder.mkdirs()
        draft.save(folder)
    }

    @Test fun `a chosen video is ready to post, also next time`() = onMain {
        val maker = opened()
        assertTrue(maker.canChoose && !maker.canGoOn && !maker.hasSomething)
        val copy = pick("mov")
        maker.choose { copy }
        assertEquals(BiteMaker.Screen.PREVIEW, maker.screen)
        assertEquals(BiteMaker.Clip.Ready(File(folder, "chosen.mov")), maker.clip)
        assertEquals(listOf("chosen.mov"), files())
        assertFalse(copy.exists())
        assertTrue(maker.hasSomething && BiteShots.isWaiting(folder))
        maker.back()
        assertTrue(maker.canGoOn)
        // Another one takes its place.
        val other = pick("mp4")
        maker.choose { other }
        assertEquals(listOf("chosen.mp4"), files())
        maker.close()

        val next = opened()
        assertEquals(BiteMaker.Screen.PREVIEW, next.screen)
        assertEquals(BiteMaker.Clip.Ready(File(folder, "chosen.mp4")), next.clip)
        assertTrue(asked.isEmpty())
    }

    @Test fun `one that can't be used is said, and the one before stays`() = onMain {
        val maker = opened()
        val good = pick("mp4")
        maker.choose { good }
        maker.back()
        val long = pick("long")
        maker.choose { long }
        assertEquals(BiteUpload.Problem.LENGTH, maker.problem)
        assertEquals(BiteMaker.Screen.CAMERA, maker.screen)
        assertFalse(maker.isChecking || long.exists())
        maker.choose { throw SecurityException("made up") }
        assertEquals(BiteUpload.Problem.UNOPENED, maker.problem)
        maker.choose { null }
        assertNull(maker.problem)
        assertEquals(listOf("chosen.mp4"), files())
    }

    @Test fun `with shots nothing is chosen over them, and they take the chosen one's place`() = onMain {
        saved(4.0)
        put("mp4", "chosen.mp4")
        val maker = opened()
        assertEquals(BiteMaker.Screen.CAMERA, maker.screen)
        assertFalse(maker.canChoose)
        val copy = pick("mp4")
        maker.choose { copy }
        assertEquals(BiteMaker.Screen.CAMERA, maker.screen)
        maker.preview()
        maker.isMade()
        assertEquals(listOf("1.mp4", "bite.mp4"), files())
    }

    // Caption, recipe and posting

    @Test fun `the caption and recipe are kept, and an empty draft isn't`() = onMain {
        saved(4.0)
        val maker = opened()
        maker.setCaption("a".repeat(501))
        maker.setRecipe(BiteDraft.Recipe("30023:x:soup", "Soup"))
        val kept = BiteDraft.load(folder)!!
        assertEquals(500, kept.caption.length)
        assertEquals("Soup", kept.recipe?.title)
        assertEquals(maker.draft.d, kept.d)
        val next = opened()
        assertEquals(kept, next.draft)
        next.setCaption(" ")
        next.setRecipe(null)
        assertEquals(listOf("1.mp4"), files())
    }

    @Test fun `a change that can't be saved is said`() = onMain {
        val maker = opened()
        folder.delete()
        maker.setCaption("Soup")
        assertTrue(maker.isUnsaved)
        assertEquals("Soup", maker.draft.caption)
        // A chosen video makes the folder again.
        val copy = pick("mp4")
        maker.choose { copy }
        assertEquals(listOf("chosen.mp4"), files())
        maker.setCaption("Soups")
        assertFalse(maker.isUnsaved)
        assertEquals(listOf("chosen.mp4", "draft.json"), files())
    }

    @Test fun `an uploaded video isn't uploaded again, unless the shots changed`() = onMain {
        saved(4.0, 3.0)
        keep(BiteDraft(video = video))
        val maker = opened()
        assertEquals(BiteMaker.Screen.PREVIEW, maker.screen)
        maker.isMade()
        maker.back()
        assertEquals(video, maker.draft.video)
        maker.deleteLastShot()
        assertEquals(video, maker.draft.video)
        maker.deleteLastShot()
        assertNull(maker.draft.video)
        assertEquals(listOf("1.mp4", "bite.mp4"), files())
    }

    /** Or the preview would show the new clip, and Post would send the old one. */
    @Test fun `nothing changes while the upload can't be dropped`() = onMain {
        saved(4.0, 3.0)
        keep(BiteDraft(video = video))
        val maker = opened()
        maker.isMade()
        maker.back()
        val shots = maker.shots
        val before = files()
        folder.setWritable(false)
        try {
            assumeFalse("the test runs as an account that may write anywhere", folder.canWrite())
            maker.deleteLastShot()
            maker.deleteLastShot()
        } finally {
            folder.setWritable(true)
        }
        assertTrue(maker.isPhoneFull)
        assertEquals(shots, maker.shots)
        assertEquals(before, files())
        assertEquals(video, maker.draft.video)
        assertEquals(video, BiteDraft.load(folder)?.video)
    }

    @Test fun `an uploaded video without shots can still be posted, once`() = onMain {
        keep(BiteDraft(video = video))
        val maker = opened()
        assertEquals(BiteMaker.Clip.Ready(null, video.url), maker.clip)
        assertFalse(maker.post { _, _ -> false })
        assertFalse(maker.isPosted)
        val posted = mutableListOf<Pair<BiteDraft, File?>>()
        assertTrue(maker.post { draft, file -> posted.add(draft to file) })
        assertFalse(maker.post { draft, file -> posted.add(draft to file) })
        assertEquals(video, posted.single().first.video)
        assertNull(posted.single().second)
        // It's being posted: nothing here writes over it.
        maker.setCaption("late")
        assertEquals("", BiteDraft.load(folder)?.caption)
    }

    @Test fun `discarding an unreadable shot also drops the upload it was in`() = onMain {
        saved(4.0)
        put("broken", "2.mp4")
        keep(BiteDraft(video = video))
        val maker = opened()
        assertEquals(BiteMaker.Screen.UNREAD, maker.screen)
        assertTrue(maker.discardUnread())
        assertEquals(BiteMaker.Screen.CAMERA, maker.screen)
        assertNull(maker.draft.video)
    }

    /** The answer was lost, or the app was closed before it came. */
    @Test fun `one that turns out to be live isn't posted again, unless it was changed`() = onMain {
        val ana = Keys.generate()
        val me = LocalSigner(ana.privkey, ana.pubkey)
        saved(4.0)
        val draft = BiteDraft(video = video)
        val template = BiteTemplate.of(draft, 1_800_000_000, null)!!
        keep(draft.copy(signed = me.signEvent(Nip71.KIND_ADDRESSABLE_SHORT_VIDEO, template.content, template.tags, template.createdAt)))
        val missing = opened(owner = me.pubkeyHex)
        val changed = opened(owner = me.pubkeyHex, found = 1)
        changed.setCaption("New")
        delay(100)
        assertNull(missing.live)
        assertNull(changed.live)
        assertTrue("1.mp4" in files())

        changed.setCaption("")
        val maker = opened(owner = me.pubkeyHex, found = 1)
        until { maker.live != null }
        assertEquals(false, maker.live?.everywhere)
        assertFalse(maker.post { _, _ -> true })
        assertFalse(BiteShots.isWaiting(folder))
    }

    // Shots that can't be read

    @Test fun `a shot that can't be read is said, and discarding it keeps the others`() = onMain {
        saved(4.0, 3.0, 2.0)
        put("broken", "2.mp4")
        val maker = opened()
        assertEquals(BiteMaker.Screen.UNREAD, maker.screen)
        assertTrue(maker.canDiscardUnread)
        // Trying again deletes nothing.
        maker.open()
        assertEquals(BiteMaker.Screen.UNREAD, maker.screen)
        assertEquals(listOf("1.mp4", "2.mp4", "3.mp4"), files())
        assertTrue(maker.discardUnread())
        assertEquals(BiteMaker.Screen.CAMERA, maker.screen)
        assertEquals(listOf(4.0, 2.0), maker.shots.map { it.seconds })
        assertEquals(listOf("1.mp4", "3.mp4"), files())
    }

    @Test fun `leaving without an answer keeps the unreadable shot, and it may be readable later`() = onMain {
        put("broken", "1.mp4")
        assertTrue(opened().close())
        assertEquals(listOf("1.mp4"), files())
        put("4", "1.mp4")
        assertEquals(listOf(4.0), opened().shots.map { it.seconds })
    }

    @Test fun `a shot that didn't record is gone after leaving, and one that did is kept`() = onMain {
        for ((words, left) in listOf("half" to emptyList<String>(), "4" to listOf("1.mp4"))) {
            val maker = opened()
            put(words, "recording.mp4")
            assertTrue(maker.close())
            assertEquals(left, files())
        }
    }

    // Recording

    private suspend fun recording(): BiteMaker = opened().also { it.camera!!.start(mayLook = true, mayListen = true) }

    @Test fun `a shot is kept when it ends, and the button waits for that`() = onMain {
        val maker = recording()
        assertEquals(BitePress.Button.READY, maker.button)
        maker.startShot()
        assertEquals(BitePress.Button.RECORDING, maker.button)
        assertFalse(maker.canGoOn || maker.canChoose || maker.canRecord)
        until { maker.camera!!.recorded == 1.0 }
        maker.endShot()
        assertEquals(BitePress.Button.READY, maker.button)
        assertEquals(listOf(4.0), maker.shots.map { it.seconds })
        assertEquals(listOf("1.mp4"), files())
    }

    @Test fun `a shot that saved nothing is said, until the next one`() = onMain {
        val maker = recording()
        rig.film = null
        maker.startShot()
        until { maker.camera!!.recorded == 1.0 }
        maker.endShot()
        assertTrue(maker.camera!!.lostShot)
        assertTrue(maker.shots.isEmpty())
        rig.film = "2"
        maker.startShot()
        assertFalse(maker.camera!!.lostShot)
        until { maker.camera!!.recorded == 1.0 }
        maker.endShot()
        assertEquals(1, maker.shots.size)
    }

    @Test fun `leaving during a shot keeps it, and turns the camera off`() = onMain {
        val maker = recording()
        maker.startShot()
        until { maker.camera!!.recorded == 1.0 }
        assertTrue(maker.close())
        assertEquals(listOf("1.mp4"), files())
        assertFalse(rig.isOn)
        assertEquals(BiteCamera.State.OFF, maker.camera!!.state)
    }

    @Test fun `a new shot drops the upload it isn't in`() = onMain {
        saved(4.0)
        keep(BiteDraft(video = video))
        val maker = recording()
        maker.isMade()
        maker.back()
        maker.startShot()
        assertNull(maker.draft.video)
        until { maker.camera!!.recorded == 1.0 }
        maker.endShot()
        assertEquals(2, maker.shots.size)
        assertNull(BiteDraft.load(folder)?.video)
    }

    @Test fun `another app takes the camera, and gives it back`() = onMain {
        val maker = recording()
        val camera = maker.camera!!
        maker.startShot()
        until { camera.recorded == 1.0 }
        rig.onTaken(true)
        assertEquals(BiteCamera.State.TAKEN, camera.state)
        until { !camera.isRecording }
        assertEquals("what was recorded stays", 1, maker.shots.size)
        assertFalse(maker.canRecord)
        rig.onTaken(false)
        assertTrue(maker.canRecord)
    }

    @Test fun `without permission or a camera it says so, and a later start works`() = onMain {
        val camera = opened().camera!!
        camera.start(mayLook = false, mayListen = true)
        assertEquals(BiteCamera.State.REFUSED, camera.state)
        rig.works = false
        camera.start(mayLook = true, mayListen = true)
        assertEquals(BiteCamera.State.MISSING, camera.state)
        rig.works = true
        camera.start(mayLook = true, mayListen = false)
        assertEquals(BiteCamera.State.READY, camera.state)
        assertFalse(camera.hasSound)
        camera.stop()
        assertEquals(BiteCamera.State.OFF, camera.state)
        assertFalse(rig.isOn)
    }

    @Test fun `closed while it was starting, the camera doesn't stay on`() = onMain {
        val maker = opened()
        val camera = maker.camera!!
        val starting = scope.launch { camera.start(mayLook = true, mayListen = true) }
        until { camera.state == BiteCamera.State.STARTING }
        maker.close()
        starting.join()
        assertFalse(rig.isOn)
        assertEquals(BiteCamera.State.OFF, camera.state)
    }
}
