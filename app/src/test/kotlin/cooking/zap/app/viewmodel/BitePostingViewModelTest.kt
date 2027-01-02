package cooking.zap.app.viewmodel

import androidx.lifecycle.viewModelScope
import cooking.zap.app.bites.BiteDeletion
import cooking.zap.app.bites.BiteDraft
import cooking.zap.app.bites.BitePost
import cooking.zap.app.bites.BiteRelays
import cooking.zap.app.bites.BiteUpload
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** One Bite being posted while its cook does something else. Same cases as the iPhone's `BitePostingTests`. */
@OptIn(ExperimentalCoroutinesApi::class)
class BitePostingViewModelTest {
    @get:Rule val temp = TemporaryFolder()
    private val folder get() = File(temp.root, "bite")
    private val ana = Keys.generate()
    private val me = LocalSigner(ana.privkey, ana.pubkey)
    private val video = BiteDraft.Video("https://v.example/a.mp4", "video/mp4", 900, 12.0)

    // The phone and the relays. Every step waits until it's let go.
    @Volatile private var account: String? = me.pubkeyHex
    @Volatile private var takes = true
    /** The relays have what was sent, whatever they said. */
    @Volatile private var finds = false
    /** The step that doesn't go on for now. */
    @Volatile private var holds: String? = null
    /** What it got to last. */
    @Volatile private var step = ""
    @Volatile private var uploads = 0
    /** One per try, though each goes to three relays. */
    private val sent = CopyOnWriteArrayList<NostrEvent>()

    @Volatile private var clock = 0L
    private val made = CopyOnWriteArrayList<BitePostingViewModel>()

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default.limitedParallelism(1))
        folder.mkdirs()
        File(folder, "1.mp4").writeText("shot")
    }

    @After fun down() {
        holds = null
        runBlocking { made.forEach { it.viewModelScope.coroutineContext.job.cancelAndJoin() } }
        Dispatchers.resetMain()
    }

    private suspend fun reach(now: String) {
        step = now
        while (holds == now) delay(5)
    }

    // The folder is only there once the test has started.
    private val by by lazy {
        BitePostingViewModel.Account(me.pubkeyHex, folder, client = { null }) { _, onProgress ->
            BitePost(
                owner = me.pubkeyHex,
                upload = {
                    uploads++
                    onProgress(0.4)
                    reach("upload")
                    video
                },
                // These two go on when they're cancelled, as a signer app may.
                poster = { withContext(NonCancellable) { reach("still") }; null },
                sign = {
                    withContext(NonCancellable) { reach("signing") }
                    me.signEvent(Nip71.KIND_ADDRESSABLE_SHORT_VIDEO, it.content, it.tags, it.createdAt)
                },
                send = { event, url ->
                    if (url == BiteDeletion.CONFIRM[0]) sent += event
                    reach("sending")
                    if (takes) BitePost.Answer.Took else BitePost.Answer.Silent
                },
                relays = { _, _, _ -> BiteRelays.Answer(if (finds) sent.toList() else emptyList()) },
                account = { account },
                client = { null },
                now = { 1_800_000_000 },
            )
        }
    }

    private fun posting(awayMs: Long = 60_000) = BitePostingViewModel({ clock }, awayMs).also { made += it }

    private fun test(what: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main) { what() } }

    private fun name(phase: BitePhase) = when (phase) {
        BitePhase.Idle -> "idle"
        is BitePhase.Uploading -> "uploading ${(phase.part * 100).toInt()}"
        BitePhase.Publishing -> "publishing"
        is BitePhase.Live -> if (phase.everywhere) "live" else "live, not everywhere"
        is BitePhase.Failed -> when (val why = phase.why) {
            is BitePhase.Failure.Upload -> "failed: upload ${why.problem}"
            BitePhase.Failure.Publishing -> "failed: publishing"
            BitePhase.Failure.Signing -> "failed: signing"
        }
    }

    private suspend fun until(what: () -> Boolean) {
        repeat(1000) {
            if (what()) return
            delay(5)
        }
        throw AssertionError("never happened")
    }

    private suspend fun BitePostingViewModel.reaches(wanted: String) {
        repeat(1000) {
            if (name(phase.value) == wanted) return
            delay(5)
        }
        assertEquals(wanted, name(phase.value))
    }

    private fun draft() = BiteDraft(caption = "Soup")
    private fun files() = folder.list().orEmpty().sorted()
    private fun deletion(d: String) =
        NostrEvent("gone", me.pubkeyHex, 1, 5, listOf(listOf("a", "34236:${me.pubkeyHex}:$d")), "", "")

    @Test fun `it says where it is, and nothing is left on the phone once it's live`() = test {
        holds = "upload"
        val posting = posting()
        assertTrue(posting.start(draft(), null, by))
        posting.reaches("uploading 40")
        assertEquals(listOf("1.mp4", "draft.json"), files())
        // Two taps on Post, or another Bite.
        assertFalse(posting.start(draft(), null, by))
        posting.release()
        assertTrue(posting.isBusy)

        holds = "sending"
        posting.reaches("publishing")
        posting.cancel()
        assertTrue(posting.isBusy)
        holds = null
        posting.reaches("live")
        assertEquals(1, uploads)
        assertEquals(1, sent.size)
        assertEquals(emptyList<String>(), files())
        posting.release()
        assertEquals("idle", name(posting.phase.value))
    }

    @Test fun `after a failure it waits for a tap, and goes on from there`() = test {
        takes = false
        val posting = posting()
        posting.start(draft(), null, by)
        posting.reaches("failed: publishing")
        assertEquals(video, BiteDraft.load(folder)?.video)
        assertEquals(listOf("1.mp4", "draft.json"), files())
        assertEquals(1, sent.size)

        takes = true
        posting.tryAgain()
        posting.reaches("live")
        assertEquals(1, uploads)
        assertEquals(2, sent.size)
        assertEquals(sent[0].id, sent[1].id)
        posting.tryAgain()
        assertEquals("live", name(posting.phase.value))
    }

    @Test fun `cancelled during the upload, the draft stays`() = test {
        holds = "upload"
        val posting = posting()
        val draft = draft()
        posting.start(draft, null, by)
        posting.reaches("uploading 40")
        posting.cancel()
        assertEquals("idle", name(posting.phase.value))
        assertEquals(draft, BiteDraft.load(folder))

        holds = null
        assertTrue(posting.start(draft, null, by))
        posting.reaches("live")
        assertEquals(1, sent.size)
    }

    @Test fun `another account neither sends nor sees it`() = test {
        holds = "upload"
        val posting = posting()
        posting.start(draft(), null, by)
        posting.reaches("uploading 40")
        posting.accountChanged(me.pubkeyHex)
        assertTrue(posting.isBusy)
        account = "someone"
        posting.accountChanged("someone")
        assertEquals("idle", name(posting.phase.value))
        holds = null
        delay(100)
        assertTrue(sent.isEmpty())
        assertEquals("idle", name(posting.phase.value))
        assertEquals(listOf("1.mp4", "draft.json"), files())

        account = me.pubkeyHex
        posting.start(draft(), null, by)
        posting.reaches("live")
        posting.accountChanged(null)
        assertEquals("idle", name(posting.phase.value))
    }

    @Test fun `it can only be tried again when that can help`() {
        assertTrue(BitePhase.Failure.Upload(null).canTryAgain)
        assertTrue(BitePhase.Failure.Upload(BiteUpload.Problem.NOT_TAKEN).canTryAgain)
        assertTrue(BitePhase.Failure.Publishing.canTryAgain)
        assertTrue(BitePhase.Failure.Signing.canTryAgain)
        for (problem in BiteUpload.Problem.entries - BiteUpload.Problem.NOT_TAKEN) {
            assertFalse("$problem", BitePhase.Failure.Upload(problem).canTryAgain)
        }
    }

    @Test fun `one that was live all along is shown, but not over one that is posting`() = test {
        val event = NostrEvent("x", me.pubkeyHex, 1, Nip71.KIND_ADDRESSABLE_SHORT_VIDEO, listOf(listOf("d", "soup")), "", "")
        val posting = posting()
        posting.showLive(event, everywhere = false)
        assertEquals("live, not everywhere", name(posting.phase.value))
        holds = "upload"
        posting.start(draft(), null, by)
        posting.showLive(event, everywhere = true)
        assertTrue(posting.isBusy)
        posting.cancel()
    }

    // The app is away from the screen

    /** Whatever it was doing, coming back never posts it. It waits for a tap. */
    @Test fun `away for long before it's sent, nothing is sent later`() {
        for (at in listOf("upload", "still", "signing")) {
            sent.clear()
            uploads = 0
            File(folder, "1.mp4").writeText("shot")
            clock = 0
            test {
                holds = at
                step = ""
                val posting = posting()
                posting.start(draft(), null, by)
                until { step == at }
                posting.left()
                // The phone had paused the app, so nothing here ran in the meantime.
                clock = 60_000
                posting.back()
                holds = null
                posting.reaches(if (at == "upload") "failed: upload null" else "failed: publishing")
                delay(50)
                assertTrue(at, sent.isEmpty())
                assertEquals(listOf("1.mp4", "draft.json"), files())

                posting.tryAgain()
                posting.reaches("live")
                assertEquals(at, 1, sent.size)
                assertEquals(at, if (at == "upload") 2 else 1, uploads)
            }
        }
    }

    @Test fun `after a long pause nothing is sent, even before the app hears that it's back`() = test {
        holds = "upload"
        val posting = posting()
        posting.start(draft(), null, by)
        until { step == "upload" }
        posting.left()
        clock = 60_000
        holds = null
        posting.reaches("failed: publishing")
        posting.back()
        delay(50)
        assertTrue(sent.isEmpty())
        assertEquals("failed: publishing", name(posting.phase.value))
    }

    @Test fun `stopped just too late, nothing is kept to post again, unless it was changed since`() {
        for (changed in listOf(false, true)) {
            File(folder, "1.mp4").writeText("shot")
            test {
                takes = false
                finds = true
                holds = "sending"
                step = ""
                val posting = posting()
                posting.start(draft(), null, by)
                until { step == "sending" }
                posting.accountChanged(null)
                if (changed) BiteDraft.load(folder)!!.copy(caption = "Stew").save(folder)
                holds = null
                if (changed) delay(200) else until { files().isEmpty() }
                assertEquals(if (changed) listOf("1.mp4", "draft.json") else emptyList<String>(), files())
                assertEquals("idle", name(posting.phase.value))
            }
        }
    }

    @Test fun `away for a moment, it goes on`() = test {
        holds = "upload"
        val posting = posting()
        posting.start(draft(), null, by)
        until { step == "upload" }
        posting.left()
        clock = 59_000
        posting.back()
        // The next time counts from its own start.
        posting.left()
        clock = 110_000
        posting.back()
        holds = null
        posting.reaches("live")
        assertEquals(1, uploads)
    }

    @Test fun `away for long while the app still runs, it stops by itself`() = test {
        holds = "upload"
        val posting = posting(awayMs = 50)
        posting.start(draft(), null, by)
        until { step == "upload" }
        posting.left()
        posting.reaches("failed: upload null")
        assertTrue(sent.isEmpty())
        posting.back()
        assertEquals("failed: upload null", name(posting.phase.value))
    }

    @Test fun `away for long after it's sent, one that a relay has is still live`() = test {
        takes = false
        finds = true
        holds = "sending"
        val posting = posting()
        posting.start(draft(), null, by)
        until { step == "sending" }
        posting.left()
        clock = 60_000
        posting.back()
        posting.reaches("live")
        assertEquals(1, sent.size)
        assertEquals(emptyList<String>(), files())
    }

    @Test fun `away for long after it's sent, and no relay has it, it waits for a tap`() = test {
        takes = false
        holds = "sending"
        val posting = posting()
        posting.start(draft(), null, by)
        until { step == "sending" }
        posting.left()
        clock = 60_000
        posting.back()
        posting.reaches("failed: publishing")
        assertEquals(1, sent.size)
        assertEquals(listOf("1.mp4", "draft.json"), files())
    }

    // Deleted

    @Test fun `a deleted Bite isn't called live`() = test {
        val posting = posting()
        val draft = draft()
        posting.start(draft, null, by)
        posting.reaches("live")
        posting.deleted(deletion("another"), folder, null)
        assertEquals("live", name(posting.phase.value))
        posting.deleted(deletion(draft.d), folder, null)
        assertEquals("idle", name(posting.phase.value))
    }

    /** The answer was lost, so the Bite was up while its draft waited here. */
    @Test fun `the draft of a deleted Bite can't bring it back`() = test {
        takes = false
        val posting = posting()
        val draft = draft()
        posting.start(draft, null, by)
        posting.reaches("failed: publishing")
        posting.deleted(deletion("another"), folder, null)
        assertEquals("failed: publishing", name(posting.phase.value))
        posting.deleted(deletion(draft.d), folder, null)
        assertEquals("idle", name(posting.phase.value))
        assertEquals(emptyList<String>(), files())
        takes = true
        posting.tryAgain()
        assertEquals("idle", name(posting.phase.value))
        assertEquals(1, sent.size)
    }

    @Test fun `what was changed since becomes a new Bite`() = test {
        takes = false
        val first = posting()
        first.start(draft(), null, by)
        first.reaches("failed: publishing")
        val changed = BiteDraft.load(folder)!!.copy(caption = "Stew")
        changed.save(folder)

        // The app was closed since.
        posting().deleted(deletion(changed.d), folder, null)
        val next = BiteDraft.load(folder)!!
        assertNotEquals(changed.d, next.d)
        assertNull(next.signed)
        assertEquals("Stew", next.caption)
        assertEquals(video, next.video)
        assertEquals(listOf("1.mp4", "draft.json"), files())
    }
}
