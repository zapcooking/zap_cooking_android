package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.RecipeDeletion
import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.FakeRelays.Mode
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.OwnRecordReader.RelayRead
import cooking.zap.app.relay.OwnRecords
import cooking.zap.app.repo.BlossomRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.RecipePublisher
import cooking.zap.app.repo.RecipeVersions
import cooking.zap.app.repo.RecipeVersions.Found
import cooking.zap.app.repo.Replaces
import cooking.zap.app.viewmodel.RecipeComposeViewModel.EditLoad
import cooking.zap.app.viewmodel.RecipeComposeViewModel.PublishState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Publishing an edit replaces the whole recipe. If the member changed it on another device,
 * that version must not be lost without them saying so, and neither must what they typed.
 *
 * Runs the real editor, publisher and relay pool, with made-up relays and keys. The member
 * saves to nos.lol, relay.primal.net and relay.nostr.net; the shared recipe relays are asked too.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecipeEditNewestTest {
    private val ownWork = OwnWork(this)
    @get:Rule val limit: Timeout = Timeout.seconds(60)

    private val keys = Keys.generate()
    private val signer = LocalSigner(keys.privkey, keys.pubkey)
    private val me = signer.pubkeyHex
    private val start = System.currentTimeMillis() / 1000 - 10_000

    private lateinit var relays: FakeRelays
    private lateinit var events: EventRepository
    private lateinit var versions: RecipeVersions
    private lateinit var publisher: RecipePublisher
    private val editor = RecipeComposeViewModel()

    @Before
    fun up() {
        // Not a test dispatcher: its clock stands still, so no timeout would ever end.
        Dispatchers.setMain(Dispatchers.Default)
        relays = FakeRelays()
        use(relays.outboxRouter(me))
    }

    private fun use(router: cooking.zap.app.relay.OutboxRouter) {
        events = EventRepository()
        versions = RecipeVersions(
            relays.pool, router, events, { emptyList() },
            OwnRecordReader.Timeouts(connectMs = 600, silentMs = 900, slowGraceMs = 300, downGraceMs = 200),
        )
        publisher = RecipePublisher(relays.pool, events, unused(), versions)
    }

    /** Photos are uploaded already, so it's never called. */
    private fun unused(): BlossomRepository {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return type.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, BlossomRepository::class.java) as BlossomRepository
    }

    @After
    fun down() {
        ownWork.of(editor)
        ownWork.cancel()
        relays.close()
        ownWork.endThenResetMain()
    }

    private fun recipe(
        title: String,
        after: Long,
        dTag: String = "pasta",
        content: String = "## Ingredients\n- pasta\n\n## Directions\n1. Boil.",
    ): NostrEvent = runBlocking {
        signer.signEvent(
            30023, content,
            listOf(
                listOf("d", dTag), listOf("title", title), listOf("image", "https://example.com/a.jpg"),
                listOf("t", "zapcooking"), listOf("t", "zapcooking-italian"),
            ),
            start + after,
        )
    }

    private fun deletion(of: NostrEvent, after: Long): List<NostrEvent> = runBlocking {
        listOf(
            signer.signEvent(30023, "", RecipeDeletion.blankedReplacementTags(of), start + after),
            signer.signEvent(5, "", RecipeDeletion.deletionRequestTags(of), start + after),
        )
    }

    private val old = recipe("Pasta", after = 0)

    private fun everywhere(vararg events: NostrEvent) = events.forEach { relays.events += "*" to it }

    private fun open(shown: NostrEvent = old): Unit = runBlocking {
        editor.openForEdit(shown, versions)
        withTimeout(20_000) { editor.editLoad.first { it != EditLoad.CHECKING } }
    }

    private fun finished(): PublishState = runBlocking {
        withTimeout(20_000) { editor.publishState.first { it != PublishState.Publishing } }
    }

    private fun publish(with: NostrSigner = signer): PublishState {
        editor.publish(publisher, with, clientTagEnabled = false)
        return finished()
    }

    /** "Publish mine", or "Try again". */
    private fun goOn(): PublishState {
        editor.publishAfterStop(publisher, signer, clientTagEnabled = false)
        return finished()
    }

    private fun published(): NostrEvent? = runBlocking {
        repeat(40) { if (relays.published.isEmpty()) kotlinx.coroutines.delay(25) }
        relays.published.map { it.second }.distinctBy { it.id }.let { assertTrue(it.size < 2); it.firstOrNull() }
    }

    private fun assertNothingPublished() {
        Thread.sleep(200)
        assertEquals(emptyList<Any>(), relays.published.toList())
    }

    private fun title(event: NostrEvent?) = event?.tags?.first { it[0] == "title" }?.get(1)

    /** Stopped, with nothing sent and the form as it was. */
    private fun assertStopped(found: Found, state: PublishState) {
        assertEquals(PublishState.Stopped(found), state)
        assertNothingPublished()
        assertEquals("My pasta", editor.title.value)
    }

    private fun assertNotChecked(state: PublishState, vararg silent: String) =
        assertStopped(Found.NotChecked(silent.toSet()), state)

    // ---- tapping Edit --------------------------------------------------------

    @Test
    fun edit_opensTheNewestVersion() {
        everywhere(old)
        relays.events += "relay.nostr.net" to recipe("Pasta from my laptop", after = 10)
        open()
        assertEquals("Pasta from my laptop", editor.title.value)
        assertFalse(editor.editUnchecked.value)
    }

    @Test
    fun edit_withNothingNewer_opensTheCopyOnScreen() {
        everywhere(old)
        open()
        assertEquals("Pasta", editor.title.value)
        assertFalse(editor.editUnchecked.value)
    }

    @Test
    fun edit_whenTheCheckFails_opensThisCopyAndSaysSo() {
        relays.all = Mode.REFUSES
        open()
        assertEquals("Pasta", editor.title.value)
        assertTrue(editor.editUnchecked.value)
    }

    @Test
    fun edit_ofADeletedRecipe_doesNotOpen() {
        everywhere(old, *deletion(old, after = 10).toTypedArray())
        open()
        assertEquals(EditLoad.DELETED, editor.editLoad.value)
        assertEquals("", editor.title.value)
    }

    @Test
    fun edit_ofARecipePublishedAgainAfterADeletion_opens() {
        val again = recipe("Pasta again", after = 20)
        everywhere(again, *deletion(old, after = 10).toTypedArray())
        open(again)
        assertEquals("Pasta again", editor.title.value)
    }

    /** Names such as "For the sauce" have a row of their own, and go back where they were. */
    @Test
    fun aRecipeWithNamesOfParts_publishedUnchanged_hasTheSameText() {
        val content = "\n## Ingredients\n\n### For the pasta\n- #10 can of tomatoes\n### For the sauce\n- 1 cup cream\n" +
            "\n\n## Directions\n\n### For the pasta\n1. Boil.\n### For the sauce\n2. Whisk.\n3. #1 fold.\n"
        val named = recipe("Pasta", after = 0, content = content)
        everywhere(named)
        open(named)
        assertEquals(
            listOf("### For the pasta", "#10 can of tomatoes", "### For the sauce", "1 cup cream"),
            editor.ingredients.value.map { it.text },
        )
        assertEquals(PublishState.Published(me, "pasta"), publish())
        assertEquals(content, published()?.content)
    }

    /** The form doesn't show the line on top, the total time or the storage section. */
    @Test
    fun textTheFormHasNoFieldFor_isPublishedAgain() {
        val content = "\nFrom my aunt.\n\n## Details\n\n- 🍳 Cook time: 10 min\n- Total time: 1 hour\n" +
            "\n## Ingredients\n\n- pasta\n\n\n## Directions\n\n1. Boil.\n\n## Storage\n\nTwo days.\n"
        val extra = recipe("Pasta", after = 0, content = content)
        everywhere(extra)
        open(extra)
        editor.setTitle("Pasta again")
        editor.updateDirection(editor.directions.value.single().id, "Boil well.")
        assertEquals(PublishState.Published(me, "pasta"), publish())
        assertEquals(content.replace("Boil.", "Boil well."), published()?.content)
    }

    /** Every reader refuses a step with a second line, and the recipe would be hidden. */
    @Test
    fun aLineBreakInARow_isPublishedAsASpace() {
        everywhere(old)
        open()
        editor.updateIngredient(editor.ingredients.value.single().id, "pasta\nsalt")
        editor.updateDirection(editor.directions.value.single().id, "Boil\nThen rest")
        editor.addDirection()
        editor.updateDirection(editor.directions.value.last().id, "Drain.\r\n\r\nServe.\n")
        assertEquals(PublishState.Published(me, "pasta"), publish())
        assertEquals(
            "\n## Ingredients\n\n- pasta salt\n\n\n## Directions\n\n1. Boil Then rest\n2. Drain. Serve.\n",
            published()?.content,
        )
        assertTrue(RecipeParser.isRecipe(published()!!))
    }

    @Test
    fun anotherOfTheirRecipes_isNeverTakenForANewerVersion() {
        everywhere(old)
        // A relay that sends recipes nobody asked for.
        val soup = Json.parseToJsonElement(ClientMessage.event(recipe("Soup", after = 10, dTag = "soup"))).jsonArray[1]
        relays.sendsFirst = { sub -> if (sub.startsWith("recipe-check-")) listOf("[\"EVENT\",\"$sub\",$soup]") else emptyList() }
        open()
        assertEquals("Pasta", editor.title.value)
        editor.setTitle("My pasta")
        assertEquals(PublishState.Published(me, "pasta"), publish())
        assertEquals("My pasta", title(published()))
    }

    @Test
    fun onlyASignedCopyOnThisPhone_countsAsANewerVersion() {
        everywhere(old)
        events.cacheEvent(recipe("Not signed", after = 10).copy(sig = ""))
        open()
        assertEquals("Pasta", editor.title.value)
        editor.setTitle("My pasta")
        assertEquals(PublishState.Published(me, "pasta"), publish())
        assertEquals("My pasta", title(published()))
    }

    @Test
    fun aSignedNewerCopyOnThisPhone_isOpened() {
        everywhere(old)
        events.cacheEvent(recipe("Pasta 2", after = 10))
        open()
        assertEquals("Pasta 2", editor.title.value)
    }

    @Test
    fun aSignedNewerCopyOnThisPhone_isOpened_alsoBehindANewestOneThatIsNotSigned() {
        everywhere(old)
        events.cacheEvent(recipe("Pasta 2", after = 10))
        events.cacheEvent(recipe("Not signed", after = 20).copy(sig = ""))
        open()
        assertEquals("Pasta 2", editor.title.value)
    }

    @Test
    fun edit_ofACopyThatIsNotSigned_opensTheSignedOne() {
        everywhere(old)
        // Also when it has the same id as the signed one.
        open(recipe("Not signed", after = 10).copy(id = old.id))
        assertEquals("Pasta", editor.title.value)
        assertFalse(editor.editUnchecked.value)
    }

    @Test
    fun edit_ofACopyThatIsNotSigned_doesNotOpen_whenNoSignedOneIsFound() {
        open(old.copy(sig = ""))
        assertTrue(editor.editUnavailable.value)
        assertFalse(editor.editUnchecked.value)
        assertEquals("", editor.title.value)
    }

    // ---- publishing ----------------------------------------------------------

    @Test
    fun publish_withNothingNewer_publishes() {
        everywhere(old)
        open()
        editor.setTitle("My pasta")
        assertEquals(PublishState.Published(me, "pasta"), publish())
        assertEquals("My pasta", title(published()))
    }

    @Test
    fun publish_overANewerVersion_asksFirst_andThenIsDatedAfterIt() {
        everywhere(old)
        open()
        editor.setTitle("My pasta")
        // Saved by a device whose clock is ahead.
        val newer = recipe("Pasta from my laptop", after = 10_020)
        relays.events += "relay.nostr.net" to newer
        assertStopped(Found.Newer(newer), publish())

        assertEquals(PublishState.Published(me, "pasta"), goOn())
        assertEquals("My pasta", title(published()))
        assertTrue(published()!!.created_at > newer.created_at)
    }

    @Test
    fun publish_asksAgain_whenAnEvenNewerOneTurnsUp() {
        everywhere(old)
        open()
        editor.setTitle("My pasta")
        val second = recipe("Second", after = 10)
        everywhere(second)
        assertStopped(Found.Newer(second), publish())
        val third = recipe("Third", after = 20)
        everywhere(third)
        assertStopped(Found.Newer(third), goOn())
        assertEquals(PublishState.Published(me, "pasta"), goOn())
    }

    @Test
    fun seeingTheNewerVersion_keepsWhatWasTyped() {
        everywhere(old)
        open()
        editor.setTitle("My pasta")
        val newer = recipe("Pasta from my laptop", after = 10)
        everywhere(newer)
        publish()
        editor.showNewerVersion()
        assertEquals("Pasta from my laptop", editor.newerVersion.value?.title)
        editor.closeNewerVersion()
        assertNull(editor.newerVersion.value)
        assertEquals("My pasta", editor.title.value)
        // Reading it isn't an answer.
        assertStopped(Found.Newer(newer), publish())
    }

    @Test
    fun publish_ofARecipeDeletedMeanwhile_asksFirst_andThenIsDatedAfterIt() {
        everywhere(old)
        open()
        editor.setTitle("My pasta")
        val deleted = deletion(old, after = 10_020)
        everywhere(*deleted.toTypedArray())
        assertStopped(Found.Deleted(deleted[0].created_at), publish())
        assertEquals(PublishState.Published(me, "pasta"), goOn())
        assertTrue(published()!!.created_at > deleted[0].created_at)
    }

    @Test
    fun publish_whenSavedElsewhereWhileTheSignerAppWasAsking_isStopped() {
        everywhere(old)
        open()
        editor.setTitle("My pasta")
        val newer = recipe("Pasta from my laptop", after = 10)
        val signerApp = object : NostrSigner by signer {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
                everywhere(newer)
                return signer.signEvent(kind, content, tags, createdAt)
            }
        }
        assertStopped(Found.Newer(newer), publish(signerApp))
    }

    // ---- relays that don't answer --------------------------------------------

    @Test
    fun publish_whenTheCheckFails_staysStoppedUntilRelaysAnswer() {
        everywhere(old)
        open()
        editor.setTitle("My pasta")
        relays.all = Mode.REFUSES
        assertNotChecked(publish())
        assertNotChecked(goOn())
        relays.all = Mode.ANSWERS
        assertEquals(PublishState.Published(me, "pasta"), goOn())
    }

    @Test
    fun oneSilentRelay_isIgnoredOnlyAfterTryAgain() {
        everywhere(old)
        open()
        editor.setTitle("My pasta")
        relays.modes["relay.nostr.net"] = Mode.SILENT
        assertNotChecked(publish(), "wss://relay.nostr.net")
        // Going back to the form and publishing isn't Try again.
        editor.keepEditing()
        assertNotChecked(publish(), "wss://relay.nostr.net")
        assertEquals(PublishState.Published(me, "pasta"), goOn())
    }

    @Test
    fun anotherSilentRelay_isNotIgnored() {
        everywhere(old)
        open()
        editor.setTitle("My pasta")
        relays.modes["relay.nostr.net"] = Mode.SILENT
        assertNotChecked(publish(), "wss://relay.nostr.net")
        relays.modes.remove("relay.nostr.net")
        relays.modes["nos.lol"] = Mode.SILENT
        assertNotChecked(goOn(), "wss://nos.lol")
    }

    @Test
    fun twoSilentRelays_areNotIgnored() {
        everywhere(old)
        open()
        editor.setTitle("My pasta")
        relays.modes["relay.nostr.net"] = Mode.SILENT
        relays.modes["nos.lol"] = Mode.SILENT
        assertNotChecked(publish(), "wss://relay.nostr.net", "wss://nos.lol")
        assertNotChecked(goOn(), "wss://relay.nostr.net", "wss://nos.lol")
    }

    @Test
    fun aSilentRelay_isNotIgnored_whenTheOthersAreOutOfDate() {
        val latest = recipe("Pasta 2", after = 10)
        everywhere(old)
        open(latest)
        editor.setTitle("My pasta")
        relays.modes["relay.nostr.net"] = Mode.SILENT
        assertNotChecked(publish(), "wss://relay.nostr.net")
        assertNotChecked(goOn(), "wss://relay.nostr.net")
    }

    @Test
    fun aSilentRelay_isNotIgnored_whenTheOthersOnlyHaveTheDeletionBeforeThisVersion() {
        val again = recipe("Pasta again", after = 20)
        val before = Replaces(again, deletedAt = start + 10)
        val read = OwnRecords(
            emptyList(), complete = true, silent = listOf("wss://b"),
            reads = listOf(RelayRead("wss://a", done = true, found = true), RelayRead("wss://b")),
            copies = mapOf("wss://a" to OwnRecords.Copy(deletedAt = start + 10)),
        )
        assertFalse(RecipeVersions.isEnough(before, read, setOf("wss://b")))
        val upToDate = read.copy(copies = mapOf("wss://a" to OwnRecords.Copy(again)))
        assertTrue(RecipeVersions.isEnough(before, upToDate, setOf("wss://b")))
    }

    @Test
    fun aNewerVersion_isShown_evenWhileARelayIsSilent() {
        everywhere(old)
        open()
        editor.setTitle("My pasta")
        val newer = recipe("Pasta from my laptop", after = 10)
        relays.events += "nos.lol" to newer
        relays.modes["relay.nostr.net"] = Mode.SILENT
        assertStopped(Found.Newer(newer), publish())
    }

    @Test
    fun theOnlyRelayTheySaveTo_isIgnoredWhenSilent_ifASharedOneHasTheRecipe() {
        val list = runBlocking { signer.signEvent(10002, "", listOf(listOf("r", "wss://only.example")), start) }
        everywhere(old, list)
        use(relays.outboxRouter())
        open()
        editor.setTitle("My pasta")
        relays.modes["only.example"] = Mode.SILENT
        assertNotChecked(publish(), "wss://only.example")
        assertEquals(PublishState.Published(me, "pasta"), goOn())
    }
}
