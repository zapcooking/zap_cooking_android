package cooking.zap.app.viewmodel

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip37
import cooking.zap.app.nostr.Nip88
import cooking.zap.app.nostr.NoteDraft
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.PowPreferences
import cooking.zap.app.repo.ProfileRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Drafts with more than text in them, opened, saved and posted from the composer. */
@OptIn(ExperimentalCoroutinesApi::class)
class WebDraftInComposerTest {
    private val ann = Keys.generate()
    private val signer = LocalSigner(ann.privkey, ann.pubkey)
    private val files = HashMap<String, SharedPreferences>()
    private val dir: File = kotlin.io.path.createTempDirectory("web-draft").toFile()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = synchronized(files) { files.getOrPut(name) { FakeSharedPreferences() } }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }
    private val relays = FakeRelays()
    private val events = EventRepository()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val screens = mutableListOf<ViewModel>()

    @Before fun up() {
        Dispatchers.setMain(Dispatchers.Default)
        InterfacePreferences(app).setPostUndoTimerEnabled(false)
        relays.takes = { _, _ -> true }
        relays.pool.updateRelays(listOf(RelayConfig("wss://nos.lol", read = true, write = true)))
        runBlocking { withTimeout(20_000) { relays.pool.ensureWriteRelaysConnected(10_000) } }
    }

    @After fun down() {
        screens.forEach { it.viewModelScope.cancel() }
        scope.cancel()
        relays.close()
        dir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private fun composer(state: SavedStateHandle = SavedStateHandle()) = ComposeViewModel(app, state).apply {
        init(ProfileRepository(app), ContactRepository(app), relays.pool, events)
        initPowState(false)
        screens += this
    }

    private fun draft(kind: Int, content: String, vararg tags: List<String>) = Nip37.Draft("a", kind, content, tags.toList(), 100)

    private fun until(what: String, done: () -> Boolean) = runBlocking {
        runCatching { withTimeout(20_000) { while (!done()) delay(20) } }.getOrElse { throw AssertionError(what, it) }
    }

    /** Time to post, for something that mustn't be. This app has no texts, so the reason can't be read here. */
    private fun publishRefused(vm: ComposeViewModel) {
        vm.publish(relays.pool, signer = signer)
        runBlocking { delay(1_500) }
    }

    private fun posts() = relays.published.filter { it.second.kind !in setOf(Nip37.KIND_DRAFT, 5) }

    private fun post(vm: ComposeViewModel): NostrEvent {
        vm.publish(relays.pool, signer = signer)
        until("posted: ${vm.error.value}") { posts().isNotEmpty() }
        return posts().first().second
    }

    /** What the relays hold after leaving the composer. */
    private fun saved(vm: ComposeViewModel): Nip37.Draft {
        vm.saveDraft(relays.pool, null, signer)
        until("saved") { relays.published.any { it.second.kind == Nip37.KIND_DRAFT } }
        val event = relays.published.last { it.second.kind == Nip37.KIND_DRAFT }.second
        return Nip37.parseDraft(event, runBlocking { signer.nip44Decrypt(event.content, signer.pubkeyHex) })!!
    }

    private val pantry = listOf("zapcooking-send", "pantry", "1700000000123")

    private fun pantryLogin() {
        relays.wantsLoginToPost += "pantry.zap.cooking"
        relays.pool.setAuthSigner { url, challenge -> signer.signEvent(22242, "", listOf(listOf("relay", url), listOf("challenge", challenge))) }
    }

    @Test fun `a Pantry draft is posted to the Pantry after its login, and nowhere else`() {
        pantryLogin()
        val vm = composer()
        vm.loadDraft(draft(1, "For members", pantry))
        val post = post(vm)
        until("done") { !vm.publishing.value }
        assertEquals(listOf("pantry.zap.cooking"), posts().map { it.first })
        assertFalse("web's own tag stays out", post.tags.any { it[0].startsWith("zapcooking-") })
        assertNull(vm.error.value)
    }

    @Test fun `not with proof of work either, which sends to public relays`() {
        pantryLogin()
        val prefs = PowPreferences(app).apply { setNoteDifficulty(8) }
        val pow = PowManager(prefs, relays.pool, relays.outboxRouter("c".repeat(64)), events, scope)
        val vm = composer()
        vm.initPowState(true)
        vm.loadDraft(draft(1, "For members", pantry))
        vm.publish(relays.pool, signer = signer, powManager = pow, powPrefs = prefs)
        until("posted: ${vm.error.value}") { posts().isNotEmpty() }
        runBlocking { delay(500) }
        assertEquals(listOf("pantry.zap.cooking"), posts().map { it.first })
    }

    @Test fun `one the Pantry refuses isn't posted, and stays in the composer and in Drafts`() {
        relays.takes = { host, _ -> host != "pantry.zap.cooking" }
        val vm = composer()
        vm.loadDraft(draft(1, "For members", pantry))
        publishRefused(vm)
        assertEquals("For members", vm.content.value.text)
        assertEquals("a", vm.currentDraftId)
        assertTrue(relays.published.none { it.first == "nos.lol" })
    }

    @Test fun `it can't be scheduled, since the scheduler posts publicly`() {
        val vm = composer()
        vm.loadDraft(draft(1, "For members", pantry))
        vm.toggleSchedule()
        vm.setScheduleTimestamp(System.currentTimeMillis() / 1000 + 86_400)
        publishRefused(vm)
        assertEquals("For members", vm.content.value.text)
        assertEquals(emptyList<Pair<String, NostrEvent>>(), relays.published.toList())
    }

    @Test fun `sent to everyone, it goes to the usual relays`() {
        val vm = composer()
        vm.loadDraft(draft(1, "For members", pantry))
        vm.sendToEveryone()
        post(vm)
        assertEquals(listOf("nos.lol"), posts().map { it.first })
    }

    @Test fun `it is still for the Pantry after the app was closed in the background`() {
        val state = SavedStateHandle()
        composer(state).loadDraft(draft(1, "For members", pantry))
        val vm = composer(state)
        assertEquals("For members", vm.content.value.text)
        assertTrue(vm.sendChoices.value.isNarrowed)
    }

    @Test fun `editing it keeps who it is for and what this app doesn't know`() {
        val vm = composer()
        vm.loadDraft(draft(1, "For members", pantry, listOf("zapcooking-new", "x"), listOf("subject", "Soup")))
        vm.updateContent(androidx.compose.ui.text.input.TextFieldValue("For all members"))
        val saved = saved(vm)
        assertEquals("a", saved.dTag)
        assertEquals("For all members", saved.content)
        assertTrue(saved.tags.toString(), saved.tags.containsAll(listOf(pantry, listOf("zapcooking-new", "x"), listOf("subject", "Soup"))))
    }

    @Test fun `a poll is saved as a poll and posted with its closing time`() {
        val vm = composer()
        vm.loadDraft(draft(1068, "Best soup?", listOf("option", "o1", "Pho"), listOf("option", "o2", "Ramen"),
            listOf("polltype", "multiplechoice"), listOf("zc-ends", """{"kind":"in","secs":3600}""")))
        assertTrue(vm.pollEnabled.value)
        vm.updatePollOption(1, "Udon")
        val saved = saved(vm)
        assertEquals(1068, saved.kind)
        assertEquals(listOf("Pho", "Udon"), NoteDraft.from(saved).poll!!.options)

        val post = post(vm)
        assertEquals(1068, post.kind)
        val left = Nip88.parseEndsAt(post)!! - System.currentTimeMillis() / 1000
        assertTrue("$left", left in 3500..3600)
        assertFalse(post.tags.any { it[0] == "zc-ends" })
    }

    @Test fun `a poll with only options is kept`() {
        val vm = composer()
        vm.togglePoll()
        assertFalse(vm.hasContent())
        vm.updatePollOption(0, "Pho")
        assertTrue(vm.hasContent())
        assertEquals(1068, saved(vm).kind)
        // The next new post continues it, without asking a relay.
        val next = composer()
        next.restoreLatestDraft(relays.pool, signer)
        assertTrue(next.pollEnabled.value)
        assertEquals("Pho", next.pollOptions.value[0])
    }

    @Test fun `a poll that has already closed isn't posted`() {
        val vm = composer()
        vm.loadDraft(draft(1068, "?", listOf("option", "a", "Pho"), listOf("option", "b", "Ramen"), listOf("endsAt", "99")))
        publishRefused(vm)
        assertEquals(0, posts().size)
        vm.clearPollEnds()
        val post = post(vm)
        assertEquals(1068, post.kind)
        assertNull(Nip88.parseEndsAt(post))
    }

    @Test fun `turning the warning on is a change worth saving`() {
        val vm = composer()
        vm.loadDraft(draft(1, "Raw meat"))
        vm.toggleExplicit()
        val saved = saved(vm)
        assertTrue(listOf("content-warning", "") in saved.tags)
        assertTrue(saved.tags.any { it[0] == "zapcooking-sensitive" && it[1] == "on" })
    }

    @Test fun `opening a draft drops what the last one left behind`() {
        val vm = composer()
        vm.loadDraft(draft(1068, "?", listOf("option", "a", "Pho"), pantry, listOf("content-warning", "")))
        vm.toggleSchedule()
        vm.loadDraft(draft(1, "#soup tonight"))
        assertFalse(vm.pollEnabled.value || vm.explicit.value || vm.scheduleEnabled.value || vm.sendChoices.value.isNarrowed)
        assertTrue("its hashtags are tags", listOf("t", "soup") in post(vm).tags)
    }

    @Test fun `a quote is saved with its link, and posted with its tag after opening it again`() {
        val quoted = NostrEvent.createUnsigned("c".repeat(64), 1, "hello", emptyList(), 50).withSignature("0".repeat(128))
        val vm = composer()
        vm.updateContent(androidx.compose.ui.text.input.TextFieldValue("Try this"))
        vm.saveDraft(relays.pool, null, signer, quoteTo = quoted)
        until("saved") { relays.published.any { it.second.kind == Nip37.KIND_DRAFT } }
        val event = relays.published.last().second
        val saved = Nip37.parseDraft(event, runBlocking { signer.nip44Decrypt(event.content, signer.pubkeyHex) })!!
        assertTrue(saved.content.startsWith("Try this\n\nnostr:nevent1"))

        val next = composer()
        next.loadDraft(saved)
        val post = post(next)
        assertEquals(1, post.tags.count { it[0] == "q" && it[1] == quoted.id })
        assertEquals(1, post.tags.count { it[0] == "p" && it[1] == quoted.pubkey })
        assertEquals("the link is there once", 1, Regex("nostr:nevent1").findAll(post.content).count())
    }

    @Test fun `a private reply opens as private`() {
        val vm = composer()
        vm.loadDraft(draft(1, "Secret", listOf("e", "c".repeat(64), "", "root"), listOf("p", "b".repeat(64)), listOf("private-reply", "1")))
        assertTrue(vm.privateReply.value)
    }

    @Test fun `an expired draft isn't listed or continued`() {
        val inner = Nip37.serializeDraftContent(signer.pubkeyHex, 1, "old soup", emptyList())
        relays.events += "nos.lol" to runBlocking {
            signer.signEvent(Nip37.KIND_DRAFT, signer.nip44Encrypt(inner, signer.pubkeyHex),
                Nip37.buildDraftTags("old", 1, nowSeconds = 50), 50)
        }
        val fresh = Nip37.serializeDraftContent(signer.pubkeyHex, 1, "new soup", emptyList())
        relays.events += "nos.lol" to runBlocking {
            signer.signEvent(Nip37.KIND_DRAFT, signer.nip44Encrypt(fresh, signer.pubkeyHex), Nip37.buildDraftTags("new", 1), 40)
        }
        val list = DraftsViewModel(app).also { screens += it }
        list.loadDrafts(relays.pool, signer)
        runBlocking { withTimeout(20_000) { list.drafts.first { it.isNotEmpty() } } }
        assertEquals(listOf("new"), list.drafts.value.map { it.dTag })
        val vm = composer()
        vm.restoreLatestDraft(relays.pool, signer)
        until("continued") { vm.currentDraftId != null }
        assertEquals("new", vm.currentDraftId)
    }

    @Test fun `a recipe's delete names its kind`() {
        val inner = Nip37.serializeDraftContent(signer.pubkeyHex, 30023, "# Biscuits", listOf(listOf("title", "Biscuits")))
        relays.events += "nos.lol" to runBlocking {
            signer.signEvent(Nip37.KIND_DRAFT, signer.nip44Encrypt(inner, signer.pubkeyHex), Nip37.buildDraftTags("r", 30023), 100)
        }
        val list = DraftsViewModel(app).also { screens += it }
        list.loadDrafts(relays.pool, signer)
        runBlocking { withTimeout(20_000) { list.drafts.first { it.isNotEmpty() } } }
        list.deleteDraft("r", relays.pool, signer)
        until("deleted") { relays.published.any { it.second.kind == Nip37.KIND_DRAFT } }
        assertEquals("30023", relays.published.first { it.second.kind == Nip37.KIND_DRAFT }.second.tags.first { it[0] == "k" }[1])
    }
}
