package cooking.zap.app.viewmodel

import cooking.zap.app.api.NoteReviewMode
import cooking.zap.app.api.NoteReviewResult
import cooking.zap.app.api.ZapCookingApi
import cooking.zap.app.cheffy.Cheffy
import cooking.zap.app.cheffy.NoteReview
import cooking.zap.app.nostr.FakeNip98Signer
import cooking.zap.app.nostr.MadeUpInvoice
import cooking.zap.app.nostr.Nip98HeaderCache
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerRejectedException
import cooking.zap.app.repo.DisclosurePreferences
import cooking.zap.app.repo.NoteReviewReplyPublisher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [NoteReviewViewModel] phase machine (CHEFFY_NOTE_REVIEW_PLAN.md,
 * Phase 2). The result → phase mapping is covered exhaustively through
 * [NoteReviewViewModel.applyResult]; the request flow (signing/loading
 * split, regenerate semantics, dead-end rotation) runs end-to-end against
 * MockWebServer with the real [ZapCookingApi] and a fake signer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NoteReviewViewModelTest {
    private val ownWork = OwnWork(this)

    private lateinit var server: MockWebServer
    private lateinit var api: ZapCookingApi
    private lateinit var signer: FakeNip98Signer
    private lateinit var vm: NoteReviewViewModel

    private val imageUrl = "https://image.nostr.build/dish.jpg"

    private val invoices = mutableMapOf<String, String>()

    /** An invoice for the price of one draft: always the same one for a [name]. */
    private fun invoice(name: String): String =
        invoices.getOrPut(name) { MadeUpInvoice.make("210n", hash = "qpzry9x8"[invoices.size]) }

    /** The kind-1 note being reviewed — the Phase 3 reply's parent. */
    private val parentEvent = NostrEvent(
        id = "ab".repeat(32),
        pubkey = "cd".repeat(32),
        created_at = 1_700_000_000L,
        kind = 1,
        tags = emptyList(),
        content = "tonight's plate",
        sig = "0".repeat(128),
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        server = MockWebServer()
        server.start()
        api = ZapCookingApi(
            baseUrl = server.url("/").toString().trimEnd('/'),
            client = OkHttpClient(),
            nip98Cache = Nip98HeaderCache(),
        )
        signer = FakeNip98Signer()
        vm = ownWork.of(NoteReviewViewModel())
        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl))
    }

    private fun landDraftViaChoose(
        mode: NoteReviewMode,
        output: String = "my edited reply",
        prefs: DisclosurePreferences? = null,
    ): NoteReviewViewModel.UiState {
        val wire = if (mode == NoteReviewMode.RECIPE) "recipe" else "comment"
        server.enqueue(jsonResponse(200, """{"ok":true,"output":"$output","mode":"$wire"}"""))
        vm.choose(mode, api, signer, prefs)
        return awaitPhase(NoteReview.Phase.DRAFT)
    }

    @After
    fun tearDown() {
        ownWork.cancel()
        server.shutdown()
        ownWork.endThenResetMain()
    }

    /** The card hides it, but this is the function that sends. */
    @Test
    fun privateReply_isNeverSentForReview() {
        vm.open(parent = parentEvent.copy(sig = ""), imageUrls = listOf(imageUrl))
        vm.choose(NoteReviewMode.COMMENT, api, signer)
        assertEquals(NoteReview.Phase.ERROR, vm.state.value.phase)
        vm.regenerate(api, signer)
        assertEquals(NoteReview.Phase.ERROR, vm.state.value.phase)
        Thread.sleep(300)
        assertEquals(0, server.requestCount)
    }

    // --- applyResult: every API result → phase (pure, no HTTP) ---

    @Test
    fun applyResult_success_landsDraftWithOutputAndCredits() {
        vm.applyResult(NoteReviewResult.Success("A lovely draft", 2))
        val s = vm.state.value
        assertEquals(NoteReview.Phase.DRAFT, s.phase)
        assertEquals("A lovely draft", s.draft)
        assertEquals(2, s.creditsRemaining)
        assertEquals("", s.message)
    }

    @Test
    fun applyResult_notMember_landsUpsell() {
        vm.applyResult(NoteReviewResult.NotMember)
        assertEquals(NoteReview.Phase.UPSELL, vm.state.value.phase)
    }

    @Test
    fun applyResult_membershipUnavailable_landsRetryableError_notUpsell() {
        vm.applyResult(NoteReviewResult.MembershipUnavailable)
        val s = vm.state.value
        assertEquals(NoteReview.Phase.ERROR, s.phase)
        assertEquals(NoteReview.MEMBERSHIP_UNAVAILABLE_LINE, s.message)
    }

    @Test
    fun applyResult_rateLimited_landsError() {
        vm.applyResult(NoteReviewResult.RateLimited(1800))
        val s = vm.state.value
        assertEquals(NoteReview.Phase.ERROR, s.phase)
        assertEquals(NoteReview.RATE_LIMITED_LINE, s.message)
    }

    @Test
    fun applyResult_deadEnd_landsDeadEndWithPoolLine() {
        vm.applyResult(NoteReviewResult.DeadEnd)
        val s = vm.state.value
        assertEquals(NoteReview.Phase.DEAD_END, s.phase)
        assertTrue(s.message in NoteReview.DEAD_END_LINES)
    }

    @Test
    fun applyResult_signFailed_landsErrorWithSignFailedLine() {
        vm.applyResult(NoteReviewResult.SignFailed)
        val s = vm.state.value
        assertEquals(NoteReview.Phase.ERROR, s.phase)
        assertEquals(NoteReview.SIGN_FAILED_LINE, s.message)
    }

    @Test
    fun applyResult_error_landsErrorWithMessageAndRotatingHeadline() {
        vm.applyResult(NoteReviewResult.Error("Network error"))
        val first = vm.state.value
        assertEquals(NoteReview.Phase.ERROR, first.phase)
        assertEquals("Network error", first.message)
        assertTrue(first.errorLine in Cheffy.ERROR_LINES)

        vm.applyResult(NoteReviewResult.Error("Still down"))
        val second = vm.state.value
        assertNotEquals(first.errorLine, second.errorLine)
        assertTrue(second.errorLine in Cheffy.ERROR_LINES)
    }

    @Test
    fun applyResult_consecutiveDeadEnds_rotateTheLine() {
        vm.applyResult(NoteReviewResult.DeadEnd)
        val first = vm.state.value.message
        vm.applyResult(NoteReviewResult.DeadEnd)
        val second = vm.state.value.message
        assertNotEquals(first, second)
        assertTrue(second in NoteReview.DEAD_END_LINES)
    }

    // --- Draft editing and reset ---

    @Test
    fun updateDraft_edits_andStartOverReturnsToChooseKeepingTheTarget() {
        vm.applyResult(NoteReviewResult.Success("Cheffy's words", null))
        vm.updateDraft("my own words")
        assertEquals("my own words", vm.state.value.draft)

        vm.startOver()
        val s = vm.state.value
        assertEquals(NoteReview.Phase.CHOOSE, s.phase)
        assertEquals("", s.draft)
        assertNull(s.mode)
        assertEquals(imageUrl, s.imageUrl) // session target survives
    }

    // --- End-to-end flow against MockWebServer ---

    @Test
    fun choose_walksSigningThenLoadingThenDraft() {
        server.enqueue(jsonResponse(200, """{"ok":true,"output":"Golden crust!","mode":"comment"}"""))
        val phases = recordPhases()

        vm.choose(NoteReviewMode.COMMENT, api, signer)
        val s = awaitPhase(NoteReview.Phase.DRAFT)

        assertEquals("Golden crust!", s.draft)
        assertEquals(NoteReviewMode.COMMENT, s.mode)
        assertTrue(s.loadingLine in Cheffy.THINKING_LINES)

        // Invariant 7: signing and loading are distinct, in order.
        val log = phases.snapshot()
        val signingAt = log.indexOf(NoteReview.Phase.SIGNING)
        val loadingAt = log.indexOf(NoteReview.Phase.LOADING)
        assertTrue("expected SIGNING in $log", signingAt >= 0)
        assertTrue("expected LOADING after SIGNING in $log", loadingAt > signingAt)
    }

    @Test
    fun regenerate_reusesTheSameModeAndImage_andSkipsTheSigningPhase() {
        server.enqueue(jsonResponse(200, """{"ok":true,"output":"Take one","mode":"recipe"}"""))
        vm.choose(NoteReviewMode.RECIPE, api, signer)
        awaitPhase(NoteReview.Phase.DRAFT)
        server.takeRequestBody() // consume request 1

        server.enqueue(jsonResponse(200, """{"ok":true,"output":"Take two","mode":"recipe"}"""))
        val phases = recordPhases()
        vm.regenerate(api, signer)
        val s = awaitPhase(NoteReview.Phase.DRAFT)

        assertEquals("Take two", s.draft)
        assertEquals(NoteReviewMode.RECIPE, s.mode)
        assertTrue(s.loadingLine in Cheffy.COOKING_LINES)

        // Same mode + same image went back to the server.
        val body = server.takeRequestBody()
        assertEquals("recipe", body["mode"]!!.jsonPrimitive.content)
        assertEquals(imageUrl, body["imageUrl"]!!.jsonPrimitive.content)

        // Regenerate goes straight to LOADING — within the NIP-98 header
        // cache TTL there is no sign to wait on.
        val log = phases.snapshot()
        assertFalse("did not expect SIGNING in $log", NoteReview.Phase.SIGNING in log)
        assertTrue("expected LOADING in $log", NoteReview.Phase.LOADING in log)
    }

    @Test
    fun consecutiveDeadEnds_endToEnd_rotateTheLine() {
        val deadEndBody = """{"ok":false,"code":"NOT_FOOD","error":"server line, never shown"}"""
        server.enqueue(jsonResponse(422, deadEndBody))
        vm.choose(NoteReviewMode.COMMENT, api, signer)
        val first = awaitPhase(NoteReview.Phase.DEAD_END).message

        vm.startOver()
        server.enqueue(jsonResponse(422, deadEndBody))
        vm.choose(NoteReviewMode.COMMENT, api, signer)
        val second = awaitPhase(NoteReview.Phase.DEAD_END).message

        assertNotEquals(first, second)
        assertTrue(first in NoteReview.DEAD_END_LINES)
        assertTrue(second in NoteReview.DEAD_END_LINES)
        // The server's line never leaks (structurally impossible — the API
        // DeadEnd carries no message — but this is the invariant to hold).
        assertFalse(first.contains("server line"))
        assertFalse(second.contains("server line"))
    }

    @Test
    fun notMember_endToEnd_landsUpsell() {
        server.enqueue(
            jsonResponse(403, """{"ok":false,"code":"NOT_MEMBER","error":"members or 21 sats"}""")
        )
        vm.choose(NoteReviewMode.COMMENT, api, signer)
        assertEquals(NoteReview.Phase.UPSELL, awaitPhase(NoteReview.Phase.UPSELL).phase)
    }

    @Test
    fun signerRejection_landsSignFailedError_withoutTouchingTheNetwork() {
        signer.failure = SignerRejectedException("declined")
        vm.choose(NoteReviewMode.COMMENT, api, signer)
        val s = awaitPhase(NoteReview.Phase.ERROR)
        assertEquals(NoteReview.SIGN_FAILED_LINE, s.message)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun nullSigner_isDefensiveSignFailedError() {
        vm.choose(NoteReviewMode.COMMENT, api, signer = null)
        val s = vm.state.value
        assertEquals(NoteReview.Phase.ERROR, s.phase)
        assertEquals(NoteReview.SIGN_FAILED_LINE, s.message)
        assertEquals(0, server.requestCount)
    }

    // --- Phase 3: publish state machine ---

    private val signedReply = NostrEvent(
        id = "ef".repeat(32),
        pubkey = "12".repeat(32),
        created_at = 1_700_000_100L,
        kind = 1,
        tags = emptyList(),
        content = "my edited reply",
        sig = "1".repeat(128),
    )

    private fun landDraft(text: String = "my edited reply") {
        vm.applyResult(NoteReviewResult.Success(text, null))
        assertEquals(NoteReview.Phase.DRAFT, vm.state.value.phase)
    }

    @Test
    fun post_fromDraft_publishesTheTrimmedDraft_andLandsPosted() {
        landDraft()
        vm.updateDraft("  make it mine  ")
        val publisher = FakePublisher(NoteReviewReplyPublisher.Outcome.Published(signedReply))

        vm.post(publisher, signer, clientTagEnabled = true)
        val s = awaitPhase(NoteReview.Phase.POSTED)

        assertEquals(1, publisher.publishCalls.size)
        assertEquals("make it mine", publisher.publishCalls[0].first)
        assertEquals(parentEvent.id, publisher.publishCalls[0].second.id)
        assertEquals(signedReply, s.postedEvent)
        assertNull(s.timeoutSignedEvent)
    }

    @Test
    fun post_isANoOpFromEveryNonDraftPhase() {
        val publisher = FakePublisher(NoteReviewReplyPublisher.Outcome.Published(signedReply))

        // CHOOSE (fresh open).
        vm.post(publisher, signer, clientTagEnabled = true)
        assertEquals(0, publisher.publishCalls.size)
        assertEquals(NoteReview.Phase.CHOOSE, vm.state.value.phase)

        // DEAD_END, UPSELL, ERROR.
        for (result in listOf(
            NoteReviewResult.DeadEnd,
            NoteReviewResult.NotMember,
            NoteReviewResult.Error("down"),
        )) {
            vm.applyResult(result)
            val phaseBefore = vm.state.value.phase
            vm.post(publisher, signer, clientTagEnabled = true)
            assertEquals(0, publisher.publishCalls.size)
            assertEquals(phaseBefore, vm.state.value.phase)
        }

        // POST_TIMEOUT and POSTED.
        for (outcome in listOf(
            NoteReviewReplyPublisher.Outcome.Timeout(signedReply),
            NoteReviewReplyPublisher.Outcome.Published(signedReply),
        )) {
            landDraft()
            vm.applyPublishOutcome(outcome)
            val phaseBefore = vm.state.value.phase
            vm.post(publisher, signer, clientTagEnabled = true)
            assertEquals(0, publisher.publishCalls.size)
            assertEquals(phaseBefore, vm.state.value.phase)
        }

        // SIGNING/LOADING (request in flight — no response enqueued, so it hangs).
        vm.startOver()
        vm.choose(NoteReviewMode.COMMENT, api, signer)
        val inFlight = vm.state.value.phase
        assertTrue(
            "expected an in-flight phase, got $inFlight",
            inFlight == NoteReview.Phase.SIGNING || inFlight == NoteReview.Phase.LOADING,
        )
        vm.post(publisher, signer, clientTagEnabled = true)
        assertEquals(0, publisher.publishCalls.size)

        // POSTING (publish in flight) — the double-post guard proper.
        val hanging = FakePublisher(NoteReviewReplyPublisher.Outcome.Published(signedReply), hang = true)
        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl))
        landDraft()
        vm.post(hanging, signer, clientTagEnabled = true)
        assertEquals(NoteReview.Phase.POSTING, vm.state.value.phase)
        vm.post(hanging, signer, clientTagEnabled = true)
        assertEquals(1, hanging.publishCalls.size)
    }

    @Test
    fun postTimeout_retainsTheSignedEvent_andRetryRepublishesTheSameIdWithoutResigning() {
        landDraft()
        val publisher = FakePublisher(NoteReviewReplyPublisher.Outcome.Timeout(signedReply))

        vm.post(publisher, signer, clientTagEnabled = true)
        val timedOut = awaitPhase(NoteReview.Phase.POST_TIMEOUT)

        assertEquals(signedReply, timedOut.timeoutSignedEvent) // invariant 2: never discarded
        assertEquals(NoteReview.POST_TIMEOUT_LINE, timedOut.message)

        publisher.nextOutcome = NoteReviewReplyPublisher.Outcome.Published(signedReply)
        vm.retryPost(publisher)
        val posted = awaitPhase(NoteReview.Phase.POSTED)

        // Retry went through publishSigned with the EXACT retained event —
        // same id, and never through the signing publish() path again.
        assertEquals(listOf(signedReply), publisher.publishSignedCalls)
        assertEquals(signedReply.id, publisher.publishSignedCalls[0].id)
        assertEquals(1, publisher.publishCalls.size)
        assertEquals(signedReply, posted.postedEvent)
    }

    @Test
    fun retryPost_isANoOpOutsidePostTimeout() {
        landDraft()
        val publisher = FakePublisher(NoteReviewReplyPublisher.Outcome.Published(signedReply))
        vm.retryPost(publisher)
        assertEquals(0, publisher.publishSignedCalls.size)
        assertEquals(NoteReview.Phase.DRAFT, vm.state.value.phase)
    }

    @Test
    fun publishFailed_returnsToDraftWithTheDraftIntact_andTheFailedLine() {
        landDraft("carefully edited words")
        val publisher = FakePublisher(NoteReviewReplyPublisher.Outcome.Failed)

        vm.post(publisher, signer, clientTagEnabled = true)
        val s = awaitPhase(NoteReview.Phase.DRAFT)

        assertEquals("carefully edited words", s.draft)
        assertEquals(NoteReview.PUBLISH_FAILED_LINE, s.postError)
        // The draft phase is live again — a fresh post attempt is legal.
        publisher.nextOutcome = NoteReviewReplyPublisher.Outcome.Published(signedReply)
        vm.post(publisher, signer, clientTagEnabled = true)
        assertEquals(NoteReview.Phase.POSTED, awaitPhase(NoteReview.Phase.POSTED).phase)
    }

    @Test
    fun signerRejectionDuringPosting_returnsToDraftWithTheSignFailedLine() {
        landDraft("carefully edited words")
        val publisher = FakePublisher(NoteReviewReplyPublisher.Outcome.SignRejected)

        vm.post(publisher, signer, clientTagEnabled = true)
        val s = awaitPhase(NoteReview.Phase.DRAFT)

        assertEquals("carefully edited words", s.draft)
        assertEquals(NoteReview.SIGN_FAILED_LINE, s.postError)
    }

    @Test
    fun post_withBlankDraftOrNullSigner_isANoOp() {
        landDraft("")
        val publisher = FakePublisher(NoteReviewReplyPublisher.Outcome.Published(signedReply))
        vm.post(publisher, signer, clientTagEnabled = true)
        assertEquals(0, publisher.publishCalls.size)
        assertEquals(NoteReview.Phase.DRAFT, vm.state.value.phase)

        landDraft("real words")
        vm.post(publisher, signer = null, clientTagEnabled = true)
        assertEquals(0, publisher.publishCalls.size)
        assertEquals(NoteReview.Phase.DRAFT, vm.state.value.phase)
        assertEquals(NoteReview.SIGN_FAILED_LINE, vm.state.value.postError)
    }

    // --- Phase 4: disclosure footer ---

    @Test
    fun choose_seedsTheToggleFromTheStoredPerModePref() {
        val prefs = FakeDisclosurePrefs()
        prefs.store(NoteReviewMode.COMMENT, true) // member opted comment ON

        landDraftViaChoose(NoteReviewMode.COMMENT, prefs = prefs)
        assertTrue(vm.state.value.disclosureOn)
    }

    @Test
    fun choose_withNoStoredPref_usesThePerModeDefaults() {
        val prefs = FakeDisclosurePrefs()
        landDraftViaChoose(NoteReviewMode.COMMENT, prefs = prefs)
        assertFalse("comment defaults OFF — the member's own voice", vm.state.value.disclosureOn)

        vm.startOver()
        landDraftViaChoose(NoteReviewMode.RECIPE, prefs = prefs)
        assertTrue("recipe defaults ON — Cheffy's structured work product", vm.state.value.disclosureOn)
    }

    @Test
    fun toggle_persistsImmediately_andRegeneratePreservesTheInSessionToggle() {
        val prefs = FakeDisclosurePrefs()
        landDraftViaChoose(NoteReviewMode.COMMENT, prefs = prefs)
        assertFalse(vm.state.value.disclosureOn)

        vm.toggleDisclosure(prefs)
        assertTrue(vm.state.value.disclosureOn)
        assertEquals(listOf(NoteReviewMode.COMMENT to true), prefs.saves) // persisted on the spot

        // The stored pref now DISAGREES with the session (someone flipped
        // it back) — regenerate must keep the in-session toggle, not
        // re-seed (seed-only-from-Choose).
        prefs.store(NoteReviewMode.COMMENT, false)
        server.enqueue(jsonResponse(200, """{"ok":true,"output":"take two","mode":"comment"}"""))
        vm.regenerate(api, signer)
        awaitPhase(NoteReview.Phase.DRAFT)
        assertTrue(vm.state.value.disclosureOn)
    }

    @Test
    fun post_appendsTheFooterOnlyAtTheHandoff_neverIntoTheEditableDraft() {
        landDraftViaChoose(NoteReviewMode.RECIPE) // recipe → disclosure defaults ON
        assertTrue(vm.state.value.disclosureOn)
        vm.updateDraft("My take on it  ") // member edit with trailing whitespace

        val publisher = FakePublisher(NoteReviewReplyPublisher.Outcome.Published(signedReply))
        vm.post(publisher, signer, clientTagEnabled = true)
        awaitPhase(NoteReview.Phase.POSTED)

        assertEquals(
            "My take on it\n\n" + NoteReview.DISCLOSURE_FOOTER,
            publisher.publishCalls[0].first,
        )
        // The editable field never contained the footer.
        assertEquals("My take on it  ", vm.state.value.draft)
        assertFalse(vm.state.value.draft.contains(NoteReview.DISCLOSURE_FOOTER))
    }

    @Test
    fun post_withToggleOff_sendsTheDraftAlone() {
        landDraftViaChoose(NoteReviewMode.COMMENT) // comment → disclosure defaults OFF
        assertFalse(vm.state.value.disclosureOn)

        val publisher = FakePublisher(NoteReviewReplyPublisher.Outcome.Published(signedReply))
        vm.post(publisher, signer, clientTagEnabled = true)
        awaitPhase(NoteReview.Phase.POSTED)

        assertEquals("my edited reply", publisher.publishCalls[0].first)
        assertFalse(publisher.publishCalls[0].first.contains(NoteReview.DISCLOSURE_FOOTER))
    }

    @Test
    fun postTimeoutRetry_neverReappliesTheFooter() {
        landDraftViaChoose(NoteReviewMode.RECIPE) // disclosure ON
        val publisher = FakePublisher(NoteReviewReplyPublisher.Outcome.Timeout(signedReply))

        vm.post(publisher, signer, clientTagEnabled = true)
        awaitPhase(NoteReview.Phase.POST_TIMEOUT)

        // The footer was baked into the content exactly once at hand-off…
        val sentContent = publisher.publishCalls[0].first
        assertEquals(1, Regex(Regex.escape(NoteReview.DISCLOSURE_FOOTER)).findAll(sentContent).count())

        // …and the retry path re-broadcasts the retained SIGNED event as
        // is: publishSigned takes no content, the signing publish() path
        // is never re-entered, so the footer function cannot run again.
        publisher.nextOutcome = NoteReviewReplyPublisher.Outcome.Published(signedReply)
        vm.retryPost(publisher)
        awaitPhase(NoteReview.Phase.POSTED)
        assertEquals(1, publisher.publishCalls.size)
        assertEquals(listOf(signedReply), publisher.publishSignedCalls)
    }

    // --- Phase 4: multi-image picker ---

    private val threeImages = listOf(
        "https://image.nostr.build/one.jpg",
        "https://image.nostr.build/two.jpg",
        "https://image.nostr.build/three.jpg",
    )

    @Test
    fun picker_defaultsToTheFirstImage_andTheRequestCarriesIt() {
        vm.open(parent = parentEvent, imageUrls = threeImages)
        assertEquals(0, vm.state.value.selectedImageIndex)

        landDraftViaChoose(NoteReviewMode.COMMENT)
        assertEquals(threeImages[0], server.takeRequestBody()["imageUrl"]!!.jsonPrimitive.content)
    }

    @Test
    fun selectingAnImageWithADraft_onlyArmsTheNextRequest() {
        vm.open(parent = parentEvent, imageUrls = threeImages)
        landDraftViaChoose(NoteReviewMode.COMMENT, output = "first draft")
        assertEquals(1, server.requestCount)

        // Web parity (CheffyNoteReview.svelte:405 — selection assigns the
        // index, no run()): no request fires, the draft stays.
        vm.selectImage(2)
        assertEquals(1, server.requestCount)
        assertEquals(NoteReview.Phase.DRAFT, vm.state.value.phase)
        assertEquals("first draft", vm.state.value.draft)

        // The NEXT regenerate sends exactly the selected URL.
        server.takeRequestBody() // consume request 1
        server.enqueue(jsonResponse(200, """{"ok":true,"output":"second draft","mode":"comment"}"""))
        vm.regenerate(api, signer)
        awaitPhase(NoteReview.Phase.DRAFT)
        assertEquals(threeImages[2], server.takeRequestBody()["imageUrl"]!!.jsonPrimitive.content)
        // Selection persisted across the regenerate.
        assertEquals(2, vm.state.value.selectedImageIndex)
    }

    @Test
    fun pickerSelection_survivesStartOver_andResetsOnOpen() {
        vm.open(parent = parentEvent, imageUrls = threeImages)
        vm.selectImage(1)

        vm.startOver()
        assertEquals(1, vm.state.value.selectedImageIndex)

        vm.open(parent = parentEvent, imageUrls = threeImages)
        assertEquals(0, vm.state.value.selectedImageIndex)
    }

    @Test
    fun selectImage_ignoresOutOfRangeIndices() {
        vm.open(parent = parentEvent, imageUrls = threeImages)
        vm.selectImage(9)
        assertEquals(0, vm.state.value.selectedImageIndex)
        vm.selectImage(-1)
        assertEquals(0, vm.state.value.selectedImageIndex)
    }

    // --- Phase 5a: credit invoice + status poll ---

    private val farFutureMs = 4_102_444_800_000L // 2100 — never expires in a test
    private fun invoiceResponse(bolt11: String = invoice("cheffy"), expiresAt: Long = farFutureMs) =
        jsonResponse(200, """{"ok":true,"invoiceId":"rr-1","bolt11":${JsonPrimitive(bolt11)},"expiresAt":$expiresAt}""")

    private fun statusResponse(status: String, balance: Int = 0) =
        jsonResponse(200, """{"ok":true,"status":"$status","balance":$balance}""")

    private fun landUpsell(pollIntervalMs: Long, inAppPayTimeoutMs: Long = 30_000) {
        vm = ownWork.of(NoteReviewViewModel(pollIntervalMs = pollIntervalMs, inAppPayTimeoutMs = inAppPayTimeoutMs))
        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl))
        server.enqueue(jsonResponse(403, """{"ok":false,"code":"NOT_MEMBER","error":"members or sats"}"""))
        vm.choose(NoteReviewMode.COMMENT, api, signer)
        awaitPhase(NoteReview.Phase.UPSELL)
    }

    private fun awaitState(predicate: (NoteReviewViewModel.UiState) -> Boolean): NoteReviewViewModel.UiState =
        runBlocking { withTimeout(10_000) { vm.state.first(predicate) } }

    /** Until [NoteReviewViewModel.startPayment] has started everything it starts. */
    private fun awaitPayJob() = await(payJob())

    private fun payJob() =
        NoteReviewViewModel::class.java.getDeclaredField("payJob").apply { isAccessible = true }.get(vm) as Job

    private fun await(job: Job) = runBlocking { withTimeout(10_000) { job.join() } }

    private fun awaitCondition(check: () -> Boolean) = runBlocking {
        withTimeout(10_000) {
            while (!check()) kotlinx.coroutines.delay(20)
        }
    }

    private fun awaitRequests(count: Int) = runBlocking {
        withTimeout(10_000) {
            while (server.requestCount < count) kotlinx.coroutines.delay(20)
        }
    }

    private fun drainRequestPaths(): List<String> {
        val paths = mutableListOf<String>()
        while (true) {
            val recorded = server.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
            paths.add(recorded.path ?: "")
        }
        return paths
    }

    @Test
    fun buy_startsThePollTheMomentTheInvoiceExists_beforeAnyPaymentAction() {
        landUpsell(pollIntervalMs = 60_000) // one immediate check, then parked
        server.enqueue(invoiceResponse())
        server.enqueue(statusResponse("pending"))

        vm.startPayment(api, signer)
        awaitPhase(NoteReview.Phase.PAYING)

        // Without ANY payment interaction, the status poll has already
        // fired: choose + invoice mint + first status check.
        awaitRequests(3)
        val paths = drainRequestPaths()
        assertTrue(paths[1].startsWith("/api/zappy/note-review/credit-invoice"))
        assertTrue(paths[2].startsWith("/api/zappy/note-review/credit-status"))
        assertEquals(invoice("cheffy"), vm.state.value.invoice?.bolt11)
    }

    @Test
    fun buyWhileALiveInvoiceExists_rePresentsIt_neverMintsASecond() {
        landUpsell(pollIntervalMs = 60_000)
        server.enqueue(invoiceResponse(bolt11 = invoice("first")))
        server.enqueue(statusResponse("pending"))

        vm.startPayment(api, signer)
        awaitPhase(NoteReview.Phase.PAYING)
        awaitRequests(3)

        vm.backFromPaying() // poll stops, invoice stays live
        assertEquals(NoteReview.Phase.UPSELL, vm.state.value.phase)
        assertEquals(invoice("first"), vm.state.value.invoice?.bolt11)

        // Buy again: NO invoice response is queued — only a status
        // response. A second mint would hang; the reuse path polls the
        // SAME invoice instead (invariant 5).
        server.enqueue(statusResponse("pending"))
        vm.startPayment(api, signer)
        awaitPhase(NoteReview.Phase.PAYING)
        awaitRequests(4)

        assertEquals(invoice("first"), vm.state.value.invoice?.bolt11)
        val paths = drainRequestPaths()
        assertEquals(1, paths.count { it.startsWith("/api/zappy/note-review/credit-invoice") })
        assertTrue(paths.last().startsWith("/api/zappy/note-review/credit-status"))
    }

    @Test
    fun expiredObservation_returnsToUpsell_andTheNextBuyMintsFresh() {
        landUpsell(pollIntervalMs = 60_000)
        server.enqueue(invoiceResponse(bolt11 = invoice("old")))
        server.enqueue(statusResponse("expired"))

        vm.startPayment(api, signer)
        val s = awaitPhase(NoteReview.Phase.UPSELL)

        assertEquals(NoteReview.INVOICE_EXPIRED_LINE, s.payError)
        assertNull(s.invoice) // dead invoice cleared — fresh mint is legal

        server.enqueue(invoiceResponse(bolt11 = invoice("new")))
        server.enqueue(statusResponse("pending"))
        vm.startPayment(api, signer)
        awaitPhase(NoteReview.Phase.PAYING)
        awaitRequests(5)
        assertEquals(invoice("new"), vm.state.value.invoice?.bolt11)
        assertEquals(2, drainRequestPaths().count { it.startsWith("/api/zappy/note-review/credit-invoice") })
    }

    @Test
    fun paidObservation_creditsAndAutoRunsThePendingMode() {
        // Web parity: beginPolling's credited branch runs `run(mode)` —
        // "Straight into drafting — they paid for this draft."
        landUpsell(pollIntervalMs = 50)
        server.enqueue(invoiceResponse())
        server.enqueue(statusResponse("pending"))
        server.enqueue(statusResponse("paid", balance = 1))
        server.enqueue(jsonResponse(200, """{"ok":true,"output":"Paid draft","mode":"comment"}"""))

        vm.startPayment(api, signer)
        val s = awaitPhase(NoteReview.Phase.DRAFT)

        assertEquals("Paid draft", s.draft)
        assertEquals(NoteReviewMode.COMMENT, s.mode) // the pending mode ran
        assertEquals(1, s.creditsRemaining)          // balance acknowledged
        assertNull(s.invoice)                        // settled invoice cleared
    }

    @Test
    fun transientPollFailure_keepsPollingUntilTheServerDecides() {
        landUpsell(pollIntervalMs = 50)
        server.enqueue(invoiceResponse())
        server.enqueue(jsonResponse(503, """{"ok":false,"error":"Payment check hiccuped — trying again shortly."}"""))
        server.enqueue(statusResponse("pending"))
        server.enqueue(statusResponse("paid", balance = 1))
        server.enqueue(jsonResponse(200, """{"ok":true,"output":"Paid draft","mode":"comment"}"""))

        vm.startPayment(api, signer)
        val s = awaitPhase(NoteReview.Phase.DRAFT)
        assertEquals(1, s.creditsRemaining)
    }

    @Test
    fun sheetClose_cancelsAHangingPoll_withoutLeakingTicks() {
        landUpsell(pollIntervalMs = 50)
        server.enqueue(invoiceResponse())
        // NO status response queued: the poll's first check hangs on the
        // wire — the worst case for a leak.
        vm.startPayment(api, signer)
        awaitPhase(NoteReview.Phase.PAYING)
        awaitRequests(3) // choose + invoice + the hanging status check

        vm.onSheetClosed()

        // Release the hanging check; a live loop would tick again within
        // 50ms — a cancelled one processes the response and stops.
        server.enqueue(statusResponse("pending"))
        Thread.sleep(400)
        assertEquals(3, server.requestCount)
        // And the observed status never mutated the closed session.
        assertEquals(NoteReview.Phase.PAYING, vm.state.value.phase)
    }

    @Test
    fun buy_isANoOpOutsideUpsell() {
        vm.startPayment(api, signer) // fresh CHOOSE
        assertEquals(NoteReview.Phase.CHOOSE, vm.state.value.phase)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun invoiceMintFailure_fallsBackToUpsellWithTheServerLine() {
        landUpsell(pollIntervalMs = 60_000)
        server.enqueue(jsonResponse(429, """{"ok":false,"code":"RATE_LIMITED","error":"Too many invoices — give the last one a moment.","retryAfter":60}"""))

        vm.startPayment(api, signer)
        val s = awaitPhase(NoteReview.Phase.UPSELL)
        assertEquals("Too many invoices — give the last one a moment.", s.payError)
        assertNull(s.invoice)
    }

    @Test
    fun draftResponsesUpdateTheVisibleBalance_andNotMemberIsAuthoritative() {
        vm.applyResult(NoteReviewResult.Success("draft one", 4))
        assertEquals(4, vm.state.value.creditsRemaining)

        // A follow-up without the additive field keeps the last balance…
        vm.applyResult(NoteReviewResult.Success("draft two", null))
        assertEquals(4, vm.state.value.creditsRemaining)

        // …and a NotMember while the balance was believed positive still
        // returns to the upsell card — the server is authoritative.
        vm.applyResult(NoteReviewResult.NotMember)
        assertEquals(NoteReview.Phase.UPSELL, vm.state.value.phase)
    }

    // --- Phase 5b: in-app wallet routing ---

    @Test
    fun inAppSuccess_showsWalletWaiting_andThePollStillDoesTheCrediting() {
        landUpsell(pollIntervalMs = 50, inAppPayTimeoutMs = 5_000)
        val wallet = FakeWalletProvider { Result.success("preimage") }
        server.enqueue(invoiceResponse(bolt11 = invoice("wallet")))
        server.enqueue(statusResponse("pending"))
        server.enqueue(statusResponse("paid", balance = 1))
        server.enqueue(jsonResponse(200, """{"ok":true,"output":"Paid draft","mode":"comment"}"""))

        vm.startPayment(api, signer, prefs = null, wallet = wallet)

        // Distinct wallet-waiting state — never the QR view.
        val paying = awaitState { it.inAppPayAttempted }
        assertFalse(paying.inAppPayFailed)

        // Advisory success — the credit still arrives via the poll.
        val s = awaitPhase(NoteReview.Phase.DRAFT)
        assertEquals(1, s.creditsRemaining)
        assertEquals(listOf(invoice("wallet")), wallet.paidInvoices)
    }

    @Test
    fun inAppTimeout_revealsTheFallbackWithTheSameBolt11_neverASecondInvoice() {
        landUpsell(pollIntervalMs = 60_000, inAppPayTimeoutMs = 150)
        val wallet = FakeWalletProvider {
            kotlinx.coroutines.delay(5_000) // never answers inside the window
            Result.success("late")
        }
        server.enqueue(invoiceResponse(bolt11 = invoice("slow")))
        server.enqueue(statusResponse("pending"))

        vm.startPayment(api, signer, prefs = null, wallet = wallet)
        val s = awaitState { it.inAppPayFailed }

        assertEquals(NoteReview.Phase.PAYING, s.phase)
        assertEquals(invoice("slow"), s.invoice?.bolt11) // SAME invoice for the QR fallback
        awaitCondition { server.requestCount >= 3 }
        assertEquals(1, drainRequestPaths().count { it.startsWith("/api/zappy/note-review/credit-invoice") })
    }

    @Test
    fun inAppThrow_revealsTheFallback() {
        landUpsell(pollIntervalMs = 60_000, inAppPayTimeoutMs = 5_000)
        val wallet = FakeWalletProvider { throw IllegalStateException("wallet exploded") }
        server.enqueue(invoiceResponse(bolt11 = invoice("boom")))
        server.enqueue(statusResponse("pending"))

        vm.startPayment(api, signer, prefs = null, wallet = wallet)
        val s = awaitState { it.inAppPayFailed }
        assertEquals(invoice("boom"), s.invoice?.bolt11)
    }

    @Test
    fun noInAppWallet_goesStraightToTheExternalAffordances() {
        landUpsell(pollIntervalMs = 60_000)
        server.enqueue(invoiceResponse())
        server.enqueue(statusResponse("pending"))

        vm.startPayment(api, signer, prefs = null, wallet = null)
        val s = awaitState { it.phase == NoteReview.Phase.PAYING && it.invoice != null }
        assertFalse(s.inAppPayAttempted)
        assertFalse(s.inAppPayFailed)
    }

    @Test
    fun advisoryFailure_doesNotBlockTheCredit_thePollIsAuthoritative() {
        // The wallet says the payment failed, but the server observed it
        // paid (e.g. it settled through another rail) — crediting comes
        // solely from the poll.
        landUpsell(pollIntervalMs = 50, inAppPayTimeoutMs = 5_000)
        val wallet = FakeWalletProvider { Result.failure(Exception("no route")) }
        server.enqueue(invoiceResponse())
        server.enqueue(statusResponse("pending"))
        server.enqueue(statusResponse("paid", balance = 1))
        server.enqueue(jsonResponse(200, """{"ok":true,"output":"Paid draft","mode":"comment"}"""))

        vm.startPayment(api, signer, prefs = null, wallet = wallet)
        val s = awaitPhase(NoteReview.Phase.DRAFT)
        assertEquals(1, s.creditsRemaining)
    }

    @Test
    fun fastSettle_leavesNoTimeoutBehind() {
        // The 30s race must clean up when the wallet answers fast — no
        // late flip to the fallback after the window would have elapsed.
        landUpsell(pollIntervalMs = 60_000, inAppPayTimeoutMs = 2_000)
        val wallet = FakeWalletProvider { Result.success("instant") }
        server.enqueue(invoiceResponse())
        server.enqueue(statusResponse("pending"))

        vm.startPayment(api, signer, prefs = null, wallet = wallet)
        awaitState { it.inAppPayAttempted }
        awaitCondition { wallet.paidInvoices.isNotEmpty() }

        Thread.sleep(2_500) // well past the window
        val s = vm.state.value
        assertEquals(NoteReview.Phase.PAYING, s.phase)
        assertFalse("a leaked timeout flipped the state", s.inAppPayFailed)
        assertTrue(s.inAppPayAttempted)
    }

    // --- Phase 5b: pending-invoice resume ---

    private val storedInvoice = cooking.zap.app.repo.StoredInvoice(
        invoiceId = "rr-stored",
        bolt11 = invoice("stored"),
        expiresAtMillis = farFutureMs,
        ownerPubkey = "ab".repeat(32), // the default FakeNip98Signer identity
    )

    @Test
    fun resume_paid_creditsWithBannerAndClearsTheStore() {
        val store = FakeInvoiceStore(stored = storedInvoice)
        server.enqueue(statusResponse("paid", balance = 2))

        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl), api = api, signer = signer, prefs = store)
        val s = awaitState { it.resumeAck }

        assertEquals(2, s.creditsRemaining)
        assertEquals(NoteReview.Phase.CHOOSE, s.phase) // never gated the sheet
        assertNull(store.stored)
    }

    @Test
    fun resume_expired_clearsSilently() {
        val store = FakeInvoiceStore(stored = storedInvoice)
        server.enqueue(statusResponse("expired"))

        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl), api = api, signer = signer, prefs = store)
        awaitCondition { store.stored == null }

        val s = vm.state.value
        assertFalse(s.resumeAck)
        assertNull(s.creditsRemaining)
    }

    @Test
    fun resume_checkFailure_keepsThePotentiallyPaidInvoice() {
        val store = FakeInvoiceStore(stored = storedInvoice)
        server.enqueue(jsonResponse(503, """{"ok":false,"error":"Payment check hiccuped — trying again shortly."}"""))

        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl), api = api, signer = signer, prefs = store)
        awaitCondition { server.requestCount >= 1 }
        Thread.sleep(150) // let the resume coroutine finish deciding

        assertEquals(storedInvoice, store.stored)
        assertFalse(vm.state.value.resumeAck)
    }

    @Test
    fun resume_pending_isReusedAtBuyTime_neverTwoInvoices() {
        val store = FakeInvoiceStore(stored = storedInvoice)
        vm = ownWork.of(NoteReviewViewModel(pollIntervalMs = 60_000))
        server.enqueue(statusResponse("pending")) // resume check keeps it

        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl), api = api, signer = signer, prefs = store)
        awaitCondition { server.requestCount >= 1 }
        assertEquals(storedInvoice, store.stored)

        server.enqueue(jsonResponse(403, """{"ok":false,"code":"NOT_MEMBER","error":"members or sats"}"""))
        vm.choose(NoteReviewMode.COMMENT, api, signer)
        awaitPhase(NoteReview.Phase.UPSELL)

        // Buy: NO invoice response queued — a second mint would hang. The
        // buy-time resolution reuses the STORED invoice (with its bolt11).
        server.enqueue(statusResponse("pending")) // buy-time resolution
        server.enqueue(statusResponse("pending")) // poll's immediate check
        vm.startPayment(api, signer, prefs = store, wallet = null)
        val s = awaitState { it.phase == NoteReview.Phase.PAYING && it.invoice != null }

        assertEquals(invoice("stored"), s.invoice?.bolt11)
        assertEquals(storedInvoice, store.stored) // still persisted, not overwritten
        assertEquals(0, drainRequestPaths().count { it.startsWith("/api/zappy/note-review/credit-invoice") })
    }

    @Test
    fun mintPersistsTheInvoice_andThePollClearsItOnPaid() {
        landUpsell(pollIntervalMs = 50)
        val store = FakeInvoiceStore()
        server.enqueue(invoiceResponse(bolt11 = invoice("mint")))
        server.enqueue(statusResponse("pending"))
        server.enqueue(statusResponse("paid", balance = 1))
        server.enqueue(jsonResponse(200, """{"ok":true,"output":"Paid draft","mode":"comment"}"""))

        vm.startPayment(api, signer, prefs = store, wallet = null)
        awaitCondition { store.stored?.bolt11 == invoice("mint") } // persisted on mint

        awaitPhase(NoteReview.Phase.DRAFT)
        assertNull(store.stored) // cleared the moment the poll observed paid
    }

    @Test
    fun pollObservedExpiry_clearsThePersistedInvoice() {
        landUpsell(pollIntervalMs = 60_000)
        val store = FakeInvoiceStore()
        server.enqueue(invoiceResponse())
        server.enqueue(statusResponse("expired"))

        vm.startPayment(api, signer, prefs = store, wallet = null)
        val s = awaitPhase(NoteReview.Phase.UPSELL)

        assertEquals(NoteReview.INVOICE_EXPIRED_LINE, s.payError)
        assertNull(store.stored)
    }

    private class FakeWalletProvider(
        private val payBehavior: suspend (String) -> Result<String>,
    ) : cooking.zap.app.repo.WalletProvider {
        val paidInvoices = java.util.concurrent.CopyOnWriteArrayList<String>()
        override val balance = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
        override val isConnected = kotlinx.coroutines.flow.MutableStateFlow(false)
        override val statusLog = kotlinx.coroutines.flow.MutableSharedFlow<String>()
        override val paymentReceived = kotlinx.coroutines.flow.MutableSharedFlow<Long>()
        override val transactionsChanged = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        override fun hasConnection(): Boolean = true
        override fun connect() {}
        override fun disconnect() {}
        override suspend fun fetchBalance(): Result<Long> = Result.success(0)
        override suspend fun payInvoice(bolt11: String): Result<String> {
            paidInvoices.add(bolt11)
            return payBehavior(bolt11)
        }
        override suspend fun makeInvoice(amountMsats: Long, description: String, expirySecs: Int): Result<String> =
            Result.failure(UnsupportedOperationException())
        override suspend fun listTransactions(limit: Int, offset: Int): Result<List<cooking.zap.app.repo.WalletTransaction>> =
            Result.success(emptyList())
    }

    // --- Identity scoping (audit B1/B2/S1) + S2: mint survives cancellation ---

    /** A different account than the default FakeNip98Signer ("ab"×32). */
    private val accountA = "cd".repeat(32)

    @Test
    fun ownedRead_treatsAForeignInvoiceAsAbsent_withoutDeletingIt() {
        // Defense-in-depth half of B1 (interface contract): even against a
        // shared store, a record owned by another key reads as absent and
        // is never deleted — its owner may still resume it.
        val store = FakeInvoiceStore(stored = storedInvoice.copy(ownerPubkey = accountA))

        assertNull(store.loadPendingInvoice(signer.pubkeyHex))
        assertEquals(storedInvoice.copy(ownerPubkey = accountA), store.loadPendingInvoice(accountA))
        assertEquals(storedInvoice.copy(ownerPubkey = accountA), store.stored) // untouched
    }

    @Test
    fun anotherAccountsPendingInvoice_neverSurfacesToTheBuyer_bMintsFresh() {
        // B1 end-to-end: A's invoice sits in the store; the session signer
        // is B. B's Buy must never see A's bolt11 — it mints fresh, and no
        // buy-time status check is even issued for the foreign invoice.
        val store = FakeInvoiceStore(stored = storedInvoice.copy(ownerPubkey = accountA))
        landUpsell(pollIntervalMs = 60_000)
        server.enqueue(invoiceResponse(bolt11 = invoice("fresh-for-b")))
        server.enqueue(statusResponse("pending"))

        vm.startPayment(api, signer, prefs = store, wallet = null)
        val s = awaitState { it.phase == NoteReview.Phase.PAYING && it.invoice != null }

        assertEquals(invoice("fresh-for-b"), s.invoice?.bolt11)
        val paths = drainRequestPaths()
        // choose → mint → poll: the request AFTER choose is the mint, not
        // a status check on A's invoice.
        assertTrue(paths[1].startsWith("/api/zappy/note-review/credit-invoice"))
        // B's mint is recorded under B's identity.
        assertEquals(signer.pubkeyHex, store.stored?.ownerPubkey)
        assertEquals(invoice("fresh-for-b"), store.stored?.bolt11)
    }

    @Test
    fun perAccountStores_bBuysFresh_aInvoiceUntouched_andAStillResumes() {
        // Production shape (per-pubkey prefs files): A and B each have
        // their own store. B's purchase leaves A's record byte-identical,
        // and switching back to A resumes A's invoice normally.
        val aRecord = storedInvoice.copy(ownerPubkey = accountA)
        val storeA = FakeInvoiceStore(stored = aRecord)
        val storeB = FakeInvoiceStore()

        // Session as B.
        landUpsell(pollIntervalMs = 60_000)
        server.enqueue(invoiceResponse(bolt11 = invoice("b")))
        server.enqueue(statusResponse("pending"))
        vm.startPayment(api, signer, prefs = storeB, wallet = null)
        awaitState { it.phase == NoteReview.Phase.PAYING && it.invoice != null }
        awaitRequests(3) // B's poll consumed its pending tick — now parked
        assertEquals(invoice("b"), storeB.stored?.bolt11)
        assertEquals(aRecord, storeA.stored) // A untouched

        // Switch back to A: fresh session, A's signer, A's store.
        val signerA = FakeNip98Signer(pubkeyHex = accountA)
        vm = ownWork.of(NoteReviewViewModel(pollIntervalMs = 60_000))
        server.enqueue(statusResponse("paid", balance = 1))
        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl), api = api, signer = signerA, prefs = storeA)
        val resumed = awaitState { it.resumeAck }

        assertEquals(1, resumed.creditsRemaining) // legit resume unbroken
        assertNull(storeA.stored)                 // cleared by the paid observation
    }

    @Test
    fun backDuringMint_stillPersistsTheMintedInvoice_forLaterReuse() {
        // S2: cancelling payJob mid-mint (Back) must not discard a
        // server-minted invoice — the NonCancellable window records it.
        landUpsell(pollIntervalMs = 60_000)
        val store = FakeInvoiceStore()
        server.enqueue(
            invoiceResponse(bolt11 = invoice("slow-mint"))
                .setBodyDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS),
        )

        vm.startPayment(api, signer, prefs = store, wallet = null)
        vm.backFromPaying() // cancels payJob while the response is on the wire
        assertEquals(NoteReview.Phase.UPSELL, vm.state.value.phase)

        awaitCondition { store.stored?.bolt11 == invoice("slow-mint") } // persisted anyway
        Thread.sleep(150)
        assertEquals(2, server.requestCount) // choose + mint — no poll for a left screen

        // And the recorded invoice is REUSED on the next Buy — no second mint.
        server.enqueue(statusResponse("pending")) // buy-time resolution
        server.enqueue(statusResponse("pending")) // poll's immediate check
        vm.startPayment(api, signer, prefs = store, wallet = null)
        val s = awaitState { it.phase == NoteReview.Phase.PAYING && it.invoice != null }
        assertEquals(invoice("slow-mint"), s.invoice?.bolt11)
        assertEquals(1, drainRequestPaths().count { it.startsWith("/api/zappy/note-review/credit-invoice") })
    }

    @Test
    fun sheetClose_whilePaying_endsTheSession_noLateStateFlips() {
        // S1's ViewModel half (the Navigation switch handlers call this):
        // close cancels the wallet attempt and the poll; nothing flips the
        // closed session's state afterwards.
        landUpsell(pollIntervalMs = 60_000, inAppPayTimeoutMs = 2_000)
        val wallet = FakeWalletProvider {
            kotlinx.coroutines.delay(2_300)
            Result.success("late")
        }
        server.enqueue(invoiceResponse())
        server.enqueue(statusResponse("pending"))

        vm.startPayment(api, signer, prefs = null, wallet = wallet)
        awaitState { it.inAppPayAttempted }
        // That state shows just before the wallet attempt can be cancelled. In the app both happen on
        // the main thread, so a close can't come in between. Here it could.
        awaitPayJob()

        vm.onSheetClosed()
        // The window is long enough that a slow machine still closes inside it.
        assertFalse("the window ended before the sheet closed", vm.state.value.inAppPayFailed)
        Thread.sleep(2_800) // past the timeout AND the wallet settle

        val s = vm.state.value
        assertFalse("a cancelled session must not flip to fallback", s.inAppPayFailed)
        assertEquals(NoteReview.Phase.PAYING, s.phase) // frozen, awaiting the next open()
    }

    // --- Only an invoice for the price of one draft is used ---

    @Test
    fun anInvoiceForAnotherAmount_isNeverShownSavedOrPaid() {
        for ((name, bolt11) in MadeUpInvoice.refused) {
            landUpsell(pollIntervalMs = 60_000)
            val wallet = FakeWalletProvider { Result.success("paid") }
            val store = FakeInvoiceStore()
            val requestsBefore = server.requestCount
            server.enqueue(invoiceResponse(bolt11 = bolt11))

            vm.startPayment(api, signer, prefs = store, wallet = wallet)
            awaitPayJob()

            val s = vm.state.value
            assertEquals(name, NoteReview.Phase.UPSELL, s.phase)
            if (bolt11.isNotEmpty()) assertEquals(name, NoteReview.INVOICE_SETUP_FAILED_LINE, s.payError)
            assertNull(name, s.invoice)
            assertNull(name, store.stored)
            assertFalse(name, s.inAppPayAttempted)
            Thread.sleep(50)
            assertEquals(name, emptyList<String>(), wallet.paidInvoices)
            assertEquals("$name: only the invoice was asked for", requestsBefore + 1, server.requestCount)
        }
    }

    @Test
    fun anEarlierInvoiceForAnotherAmount_isReplaced_andNeverPaid() {
        for ((name, bolt11) in MadeUpInvoice.otherAmounts) {
            landUpsell(pollIntervalMs = 60_000)
            val wallet = FakeWalletProvider { Result.success("paid") }
            val store = FakeInvoiceStore(stored = storedInvoice.copy(bolt11 = bolt11))
            val requestsBefore = server.requestCount
            server.enqueue(statusResponse("pending")) // the earlier one
            server.enqueue(invoiceResponse(bolt11 = invoice("right")))
            server.enqueue(statusResponse("pending"))

            vm.startPayment(api, signer, prefs = store, wallet = wallet)
            awaitPayJob()
            awaitCondition { wallet.paidInvoices.isNotEmpty() }
            awaitRequests(requestsBefore + 3)

            assertEquals(name, invoice("right"), vm.state.value.invoice?.bolt11)
            assertEquals(name, invoice("right"), store.stored?.bolt11)
            assertEquals(name, listOf(invoice("right")), wallet.paidInvoices)
        }
    }

    // --- A closed sheet's request leaves the next sheet alone ---

    @Test
    fun aRequestThatFailsAfterTheClose_leavesTheNextSheetAlone() = withAMainThreadOfItsOwn {
        val asked = CountDownLatch(1)
        val fails = CountDownLatch(1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                asked.countDown()
                fails.await(20, TimeUnit.SECONDS)
                return MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
            }
        }
        vm = ownWork.of(NoteReviewViewModel())
        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl))
        vm.choose(NoteReviewMode.COMMENT, api, signer)
        val closedRequest = requestJob()
        assertTrue(asked.await(10, TimeUnit.SECONDS))

        vm.onSheetClosed()
        vm.open(parent = parentEvent.copy(id = "ef".repeat(32)), imageUrls = listOf(imageUrl))
        val nextSheet = vm.state.value
        fails.countDown()
        await(closedRequest)

        assertEquals(nextSheet, vm.state.value)
    }

    @Test
    fun aSignatureThatArrivesAfterTheClose_leavesTheNextSheetAlone() = withAMainThreadOfItsOwn {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                jsonResponse(500, """{"ok":false,"error":"no"}""")
        }
        val first = SlowSigner(signer)
        val next = SlowSigner(FakeNip98Signer(pubkeyHex = accountA))
        vm = ownWork.of(NoteReviewViewModel())
        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl))
        vm.choose(NoteReviewMode.COMMENT, api, first)
        val closedRequest = requestJob()
        assertTrue(first.asked.await(10, TimeUnit.SECONDS))

        vm.onSheetClosed()
        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl))
        vm.choose(NoteReviewMode.COMMENT, api, next)
        first.signs.countDown()
        await(closedRequest)

        assertEquals("still waiting for its own signature", NoteReview.Phase.SIGNING, vm.state.value.phase)
        next.signs.countDown()
        awaitPhase(NoteReview.Phase.ERROR)
    }

    @Test
    fun aRefusalThatArrivesAfterTheClose_leavesTheNextSheetAlone() = withAMainThreadOfItsOwn {
        val publisher = LateRefusalPublisher()
        vm = ownWork.of(NoteReviewViewModel())
        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl))
        landDraft()
        vm.post(publisher, signer, clientTagEnabled = true)
        val closedPost = postJob()
        assertTrue(publisher.asked.await(10, TimeUnit.SECONDS))

        vm.onSheetClosed()
        vm.open(parent = parentEvent.copy(id = "ef".repeat(32)), imageUrls = listOf(imageUrl))
        val nextSheet = vm.state.value
        publisher.refuses.complete(Unit)
        await(closedPost)

        assertEquals(nextSheet, vm.state.value)
    }

    /**
     * A main thread of its own, as in the app. The usual test dispatcher turns a request
     * that fails after the close into a cancellation, which hides the problem.
     */
    private fun withAMainThreadOfItsOwn(test: () -> Unit) {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            Dispatchers.setMain(main)
            test()
        }
    }

    private fun requestJob() =
        NoteReviewViewModel::class.java.getDeclaredField("requestJob").apply { isAccessible = true }.get(vm) as Job

    private fun postJob() =
        NoteReviewViewModel::class.java.getDeclaredField("postJob").apply { isAccessible = true }.get(vm) as Job

    /** Reports a refused signature once [refuses] completes, even if the post was cancelled meanwhile. */
    private class LateRefusalPublisher : NoteReviewReplyPublisher {
        val asked = CountDownLatch(1)
        val refuses = CompletableDeferred<Unit>()

        override suspend fun publish(
            content: String,
            parent: NostrEvent,
            signer: NostrSigner,
            clientTagEnabled: Boolean,
        ): NoteReviewReplyPublisher.Outcome {
            asked.countDown()
            withContext(NonCancellable) { refuses.await() }
            return NoteReviewReplyPublisher.Outcome.SignRejected
        }

        override suspend fun publishSigned(event: NostrEvent, parent: NostrEvent) =
            error("nothing was signed")
    }

    /** Signs once [signs] opens, even if the request was cancelled meanwhile. */
    private class SlowSigner(private val signer: NostrSigner) : NostrSigner by signer {
        val asked = CountDownLatch(1)
        val signs = CountDownLatch(1)

        override suspend fun signEvent(
            kind: Int,
            content: String,
            tags: List<List<String>>,
            createdAt: Long,
        ): NostrEvent {
            asked.countDown()
            signs.await(20, TimeUnit.SECONDS)
            return signer.signEvent(kind, content, tags, createdAt)
        }
    }

    // --- Closing the sheet, or Back, stops the payment ---

    @Test
    fun aNormalPurchase_asksTheWalletOnce() {
        landUpsell(pollIntervalMs = 60_000)
        val wallet = FakeWalletProvider { Result.success("paid") }
        server.enqueue(invoiceResponse(bolt11 = invoice("once")))
        server.enqueue(statusResponse("pending"))

        vm.startPayment(api, signer, prefs = FakeInvoiceStore(), wallet = wallet)
        awaitPayJob()
        awaitCondition { wallet.paidInvoices.isNotEmpty() }
        Thread.sleep(150)

        assertEquals(listOf(invoice("once")), wallet.paidInvoices)
    }

    @Test
    fun closeWhileTheInvoiceIsMade_savesIt_andNeverAsksTheWallet() {
        landUpsell(pollIntervalMs = 60_000)
        val wallet = FakeWalletProvider { Result.success("paid") }
        val store = FakeInvoiceStore()
        server.enqueue(invoiceResponse(bolt11 = invoice("closed")))
        server.enqueue(statusResponse("pending"))
        val arrives = java.util.concurrent.CountDownLatch(1)

        vm.startPayment(apiHoldingTheFirstInvoice(arrives), signer, prefs = store, wallet = wallet)
        awaitRequests(2) // choose + the invoice, still on its way
        vm.onSheetClosed()
        arrives.countDown()

        assertStoppedWithoutPaying(wallet, requests = 2)
        assertEquals(invoice("closed"), store.stored?.bolt11)
    }

    @Test
    fun closeWhileAnEarlierInvoiceIsChecked_keepsIt_andNeverAsksTheWallet() {
        // A main thread of its own, as in the app. The usual test dispatcher turns a
        // check that fails after the close into a cancellation, which hides the problem.
        val main = java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        landUpsell(pollIntervalMs = 60_000)
        val wallet = FakeWalletProvider { Result.success("paid") }
        val store = FakeInvoiceStore(stored = storedInvoice)
        val checking = java.util.concurrent.CountDownLatch(1)
        val fails = java.util.concurrent.CountDownLatch(1)
        // A failed check counts as "still unpaid", so the app would go on to pay.
        val failing = ZapCookingApi(
            baseUrl = server.url("/").toString().trimEnd('/'),
            client = OkHttpClient.Builder().addInterceptor {
                checking.countDown()
                fails.await(20, java.util.concurrent.TimeUnit.SECONDS)
                throw java.io.IOException("no connection")
            }.build(),
            nip98Cache = Nip98HeaderCache(),
        )

        vm.startPayment(failing, signer, prefs = store, wallet = wallet)
        assertTrue(checking.await(10, java.util.concurrent.TimeUnit.SECONDS))
        vm.onSheetClosed()
        fails.countDown()

        assertStoppedWithoutPaying(wallet, requests = 1) // only choose
        assertEquals(storedInvoice, store.stored)
        main.close()
    }

    @Test
    fun backWhileTheInvoiceIsMade_thenBuyAgain_paysOnlyOnce_andKeepsTheSecond() {
        landUpsell(pollIntervalMs = 60_000)
        val wallet = FakeWalletProvider { Result.success("paid") }
        val store = FakeInvoiceStore()
        val arrives = java.util.concurrent.CountDownLatch(1)
        server.enqueue(invoiceResponse(bolt11 = invoice("first")))
        server.enqueue(invoiceResponse(bolt11 = invoice("second")))
        server.enqueue(statusResponse("pending"))
        server.enqueue(statusResponse("pending"))

        vm.startPayment(apiHoldingTheFirstInvoice(arrives), signer, prefs = store, wallet = wallet)
        val firstPurchase = payJob()
        awaitRequests(2)
        vm.backFromPaying()
        vm.startPayment(api, signer, prefs = store, wallet = wallet)
        awaitPayJob()
        assertEquals(invoice("second"), store.stored?.bolt11)
        arrives.countDown() // the first invoice lands after the second
        await(firstPurchase)
        awaitCondition { wallet.paidInvoices.isNotEmpty() }
        Thread.sleep(300)

        assertEquals("on screen", invoice("second"), vm.state.value.invoice?.bolt11)
        assertEquals("saved", invoice("second"), store.stored?.bolt11)
        assertEquals(listOf(invoice("second")), wallet.paidInvoices)
    }

    @Test
    fun backThenBuyAgain_whenTheFirstInvoiceLandsFirst_stillSavesTheSecond() {
        landUpsell(pollIntervalMs = 60_000)
        val store = FakeInvoiceStore()
        val firstArrives = java.util.concurrent.CountDownLatch(1)
        val secondArrives = java.util.concurrent.CountDownLatch(1)
        server.enqueue(invoiceResponse(bolt11 = invoice("first")))
        server.enqueue(invoiceResponse(bolt11 = invoice("second")))
        server.enqueue(statusResponse("pending"))

        vm.startPayment(apiHoldingTheFirstInvoice(firstArrives), signer, prefs = store, wallet = null)
        val firstPurchase = payJob()
        awaitRequests(2)
        vm.backFromPaying()
        vm.startPayment(apiHoldingTheFirstInvoice(secondArrives), signer, prefs = store, wallet = null)
        awaitRequests(3)
        firstArrives.countDown()
        await(firstPurchase)
        assertEquals(invoice("first"), store.stored?.bolt11)
        assertNull("the first invoice isn't shown in the second purchase", vm.state.value.invoice)
        secondArrives.countDown()
        awaitPayJob()

        assertEquals("on screen", invoice("second"), vm.state.value.invoice?.bolt11)
        assertEquals("saved", invoice("second"), store.stored?.bolt11)
    }

    @Test
    fun aLateInvoice_belongsToTheSheetThatAskedForIt() {
        landUpsell(pollIntervalMs = 60_000)
        val wallet = FakeWalletProvider { Result.success("paid") }
        val store = FakeInvoiceStore()
        val arrives = java.util.concurrent.CountDownLatch(1)
        server.enqueue(invoiceResponse(bolt11 = invoice("late")))
        vm.startPayment(apiHoldingTheFirstInvoice(arrives), signer, prefs = store, wallet = wallet)
        val latePurchase = payJob()
        awaitRequests(2)
        vm.onSheetClosed()

        val nextSigner = FakeNip98Signer(pubkeyHex = accountA)
        val nextWallet = FakeWalletProvider { Result.success("paid") }
        val nextStore = FakeInvoiceStore()
        vm.open(parent = parentEvent, imageUrls = listOf(imageUrl))
        server.enqueue(jsonResponse(403, """{"ok":false,"code":"NOT_MEMBER","error":"members or sats"}"""))
        vm.choose(NoteReviewMode.COMMENT, api, nextSigner)
        awaitPhase(NoteReview.Phase.UPSELL)
        arrives.countDown()
        await(latePurchase)
        assertNull("shown in another sheet", vm.state.value.invoice)

        server.enqueue(invoiceResponse(bolt11 = invoice("own")))
        server.enqueue(statusResponse("pending"))
        vm.startPayment(api, nextSigner, prefs = nextStore, wallet = nextWallet)
        awaitPayJob()
        awaitCondition { nextWallet.paidInvoices.isNotEmpty() }

        assertEquals(listOf(invoice("own")), nextWallet.paidInvoices)
        assertEquals(invoice("own"), nextStore.stored?.bolt11)
        assertEquals(invoice("late"), store.stored?.bolt11)
        assertEquals(emptyList<String>(), wallet.paidInvoices)
    }

    /** Holds back the first invoice that arrives through it until [arrives] opens. */
    private fun apiHoldingTheFirstInvoice(arrives: java.util.concurrent.CountDownLatch): ZapCookingApi {
        val held = java.util.concurrent.atomic.AtomicBoolean(false)
        return ZapCookingApi(
            baseUrl = server.url("/").toString().trimEnd('/'),
            client = OkHttpClient.Builder().addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (chain.request().url.encodedPath.endsWith("/credit-invoice") && held.compareAndSet(false, true)) {
                    check(arrives.await(20, java.util.concurrent.TimeUnit.SECONDS)) { "never released" }
                }
                response
            }.build(),
            nip98Cache = Nip98HeaderCache(),
        )
    }

    /** After a close: the purchase has ended, with no wallet payment and no request beyond [requests]. */
    private fun assertStoppedWithoutPaying(wallet: FakeWalletProvider, requests: Int) {
        awaitPayJob()
        assertFalse("a wallet payment was started after the close", vm.state.value.inAppPayAttempted)
        Thread.sleep(300)
        assertEquals("the wallet was asked after the close", emptyList<String>(), wallet.paidInvoices)
        assertEquals("a request was sent after the close", requests, server.requestCount)
    }

    // --- Audit NOTE pins ---

    @Test
    fun paidAutoRun_carriesTheSelectedImageAndTheInSessionToggle() {
        // N6: the credited auto-run must reuse the live session state —
        // the picked photo and the member's toggle, never defaults.
        vm = ownWork.of(NoteReviewViewModel(pollIntervalMs = 50))
        vm.open(parent = parentEvent, imageUrls = threeImages)
        vm.selectImage(2)

        val prefs = FakeDisclosurePrefs() // comment defaults OFF
        server.enqueue(jsonResponse(403, """{"ok":false,"code":"NOT_MEMBER","error":"members or sats"}"""))
        vm.choose(NoteReviewMode.COMMENT, api, signer, prefs)
        awaitPhase(NoteReview.Phase.UPSELL)

        vm.toggleDisclosure(prefs) // in-session ON
        prefs.store(NoteReviewMode.COMMENT, false) // stored now disagrees — only a re-seed would pick it up

        server.enqueue(invoiceResponse())
        server.enqueue(statusResponse("pending"))
        server.enqueue(statusResponse("paid", balance = 1))
        server.enqueue(jsonResponse(200, """{"ok":true,"output":"Paid draft","mode":"comment"}"""))
        vm.startPayment(api, signer, prefs = null, wallet = null)
        val s = awaitPhase(NoteReview.Phase.DRAFT)

        assertTrue("in-session toggle survived the payment detour", s.disclosureOn)
        assertEquals(2, s.selectedImageIndex)

        // The auto-run request carried the SELECTED image.
        var reviewBody: kotlinx.serialization.json.JsonObject? = null
        while (true) {
            val recorded = server.takeRequest(100, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
            if (recorded.path == "/api/zappy/note-review") {
                reviewBody = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
            }
        }
        assertEquals(threeImages[2], reviewBody!!["imageUrl"]!!.jsonPrimitive.content)
    }

    @Test
    fun buyDoubleTap_whilePaying_isANoOp() {
        // N7: the phase guard, exercised at the exact spot a double-tap
        // lands — PAYING itself.
        landUpsell(pollIntervalMs = 60_000)
        server.enqueue(invoiceResponse())
        server.enqueue(statusResponse("pending"))

        vm.startPayment(api, signer)
        awaitState { it.phase == NoteReview.Phase.PAYING && it.invoice != null }
        awaitRequests(3)

        vm.startPayment(api, signer) // the double tap
        Thread.sleep(150)

        assertEquals(3, server.requestCount) // no second mint, no second poll
        assertEquals(1, drainRequestPaths().count { it.startsWith("/api/zappy/note-review/credit-invoice") })
    }

    private class FakeInvoiceStore(
        var stored: cooking.zap.app.repo.StoredInvoice? = null,
    ) : cooking.zap.app.repo.PendingInvoiceStore {
        override fun storePendingInvoice(invoice: cooking.zap.app.repo.StoredInvoice) {
            stored = invoice
        }
        override fun loadPendingInvoiceRecord(): cooking.zap.app.repo.StoredInvoice? = stored
        override fun clearPendingInvoice() {
            stored = null
        }
    }

    private class FakeDisclosurePrefs : DisclosurePreferences {
        private val stored = mutableMapOf<NoteReviewMode, Boolean>()
        val saves = mutableListOf<Pair<NoteReviewMode, Boolean>>()

        fun store(mode: NoteReviewMode, enabled: Boolean) {
            stored[mode] = enabled
        }

        override fun isDisclosureEnabled(mode: NoteReviewMode): Boolean =
            stored[mode] ?: NoteReview.defaultDisclosure(mode)

        override fun setDisclosureEnabled(mode: NoteReviewMode, enabled: Boolean) {
            saves.add(mode to enabled)
            stored[mode] = enabled
        }
    }

    private class FakePublisher(
        var nextOutcome: NoteReviewReplyPublisher.Outcome,
        private val hang: Boolean = false,
    ) : NoteReviewReplyPublisher {
        val publishCalls = mutableListOf<Pair<String, NostrEvent>>()
        val publishSignedCalls = mutableListOf<NostrEvent>()
        private val never = CompletableDeferred<Unit>()

        override suspend fun publish(
            content: String,
            parent: NostrEvent,
            signer: NostrSigner,
            clientTagEnabled: Boolean,
        ): NoteReviewReplyPublisher.Outcome {
            publishCalls.add(content to parent)
            if (hang) never.await()
            return nextOutcome
        }

        override suspend fun publishSigned(
            event: NostrEvent,
            parent: NostrEvent,
        ): NoteReviewReplyPublisher.Outcome {
            publishSignedCalls.add(event)
            if (hang) never.await()
            return nextOutcome
        }
    }

    // --- helpers ---

    private fun jsonResponse(code: Int, body: String): MockResponse =
        MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private fun MockWebServer.takeRequestBody() =
        Json.parseToJsonElement(takeRequest().body.readUtf8()).jsonObject

    private fun awaitPhase(vararg phases: NoteReview.Phase): NoteReviewViewModel.UiState =
        runBlocking {
            withTimeout(10_000) { vm.state.first { it.phase in phases } }
        }

    /** Records every phase the state passes through, in order. */
    private inner class PhaseLog {
        private val phases = mutableListOf<NoteReview.Phase>()
        private val job: Job = CoroutineScope(Dispatchers.Unconfined).launch {
            vm.state.collect { s ->
                synchronized(phases) {
                    if (phases.lastOrNull() != s.phase) phases.add(s.phase)
                }
            }
        }

        fun snapshot(): List<NoteReview.Phase> {
            job.cancel()
            return synchronized(phases) { phases.toList() }
        }
    }

    private fun recordPhases() = PhaseLog()
}
