package cooking.zap.app.viewmodel

import cooking.zap.app.R
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.MadeUpInvoice
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.nostr.SignerRejectedException
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.NwcRpcError
import cooking.zap.app.repo.PaymentProblem
import cooking.zap.app.repo.WalletProvider
import cooking.zap.app.repo.ZapNotStartedException
import cooking.zap.app.repo.ZapPaymentException
import cooking.zap.app.repo.ZapSender
import cooking.zap.app.repo.ZapUnansweredException
import cooking.zap.app.ui.util.UnclearInvoices
import cooking.zap.app.ui.util.isUnclearZap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * A zap that fails is told once, whatever screen it was sent from, and never as "failed" when it
 * may have been paid. The relays, the server and the wallet are made up. No Compose runs in this
 * suite, so where the message is shown is read from the source.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ZapFailureTest {
    private val ownWork = OwnWork(this)
    @get:Rule val folder = TemporaryFolder()
    @get:Rule val limit: Timeout = Timeout.seconds(120)
    private val relays = FakeRelays()
    private val now = System.currentTimeMillis() / 1000
    private lateinit var phone: OwnListsPhone

    @Before fun setUp() {
        Dispatchers.setMain(Dispatchers.Default)
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        runBlocking { withTimeout(10_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } } }
    }

    @After fun tearDown() {
        ownWork.cancel()
        relays.close()
        ownWork.endThenResetMain()
    }

    private fun signer() = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }

    /** A phone with a wallet that answers every payment with [paid], and a post by someone who can be zapped. */
    private suspend fun ready(signs: ((LocalSigner) -> NostrSigner)? = null, paid: () -> Result<String>): NostrEvent {
        val cook = signer()
        relays.events.clear()
        phone = OwnListsPhone(relays, signer(), dir = folder.newFolder()).also { ownWork.of("OwnListsPhone", it.scope) }
        relays.events += "*" to cook.signEvent(0, """{"name":"cook","lud16":"cook@lnurl.test"}""", emptyList(), now - 100)
        phone.askForEvents(0)
        val wallet = java.lang.reflect.Proxy.newProxyInstance(
            WalletProvider::class.java.classLoader, arrayOf(WalletProvider::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "hasConnection" -> true
                "isConnected" -> MutableStateFlow(true)
                else -> error("not used here: ${method.name}")
            }
        } as WalletProvider
        val paying = object : WalletProvider by wallet {
            override suspend fun payInvoice(bolt11: String) = paid()
        }
        val server = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val body = if (url.encodedPath == "/pay") """{"pr":${JsonPrimitive(MadeUpInvoice.exact)}}""" else
                """{"callback":"https://${url.host}/pay","allowsNostr":true,"minSendable":1000,"maxSendable":100000000}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        val sender = ZapSender(phone.keys, { paying }, phone.pool, phone.relayLists, server, InterfacePreferences(phone.app))
        sender.signer = signs?.invoke(phone.me) ?: phone.me
        for ((name, value) in mapOf("zapSender" to sender, "getWalletProvider" to { paying })) {
            SocialActionManager::class.java.getDeclaredField(name).apply { isAccessible = true }.set(phone.actions, value)
        }
        return cook.signEvent(1, "soup", emptyList(), now - 50)
    }

    private val failures get() = phone.actions.zapFailures.value

    /** Each way to zap from a screen, with what a failure is marked with. */
    private fun ways(note: NostrEvent) = mapOf<String, Pair<String, () -> Unit>>(
        "post" to (note.id to { phone.actions.sendZap(note, 21_000) }),
        "profile or message" to (note.pubkey to { phone.actions.sendZapToPubkey(note.pubkey, 21_000) }),
        "poll vote" to (note.id to { phone.actions.sendZapPollVote(note, 0, 21_000) }),
    )

    private suspend fun ended() {
        withTimeout(10_000) { phone.actions.zapInProgress.first { it.isEmpty() } }
        delay(200) // anything told twice would be here by now
    }

    @Test fun `a failure is told once, with what was zapped`() = runBlocking {
        val note = ready { Result.failure(NwcRpcError("INSUFFICIENT_BALANCE", "too little")) }
        for ((way, zap) in ways(note)) {
            zap.second()
            ended()
            val told = failures.single()
            assertEquals(way, zap.first, told.id)
            assertEquals(way, ZapFailure.Kind.NOT_ENOUGH, told.kind)
            phone.actions.zapFailureSeen(told)
            assertEquals("$way: gone once it's closed", emptyList<ZapFailure>(), failures)
        }
        assertEquals(emptyList<String>(), phone.sentZaps.toList())
    }

    @Test fun `a zap that may have been paid is told as that`() = runBlocking {
        val note = ready { Result.failure(NwcRpcError("INTERNAL", "something broke")) }
        for ((way, zap) in ways(note)) {
            zap.second()
            ended()
            assertEquals(way, ZapFailure.Kind.MAY_HAVE_BEEN_PAID, failures.single().kind)
            phone.actions.zapFailureSeen(failures.single())
        }
        val card = phone.actions.sendZapAndReport(note, 21_000).exceptionOrNull()
        assertEquals(PaymentProblem.UNCONFIRMED, (card as ZapPaymentException).problem)
    }

    @Test fun `the invoice card tells its own failure`() = runBlocking {
        val note = ready { Result.failure(NwcRpcError("PAYMENT_FAILED", "no route")) }
        val error = phone.actions.sendZapAndReport(note, 21_000).exceptionOrNull()
        assertEquals(PaymentProblem.NOT_SENT, (error as ZapPaymentException).problem)
        ended()
        assertEquals("not told a second time", emptyList<ZapFailure>(), failures)
    }

    @Test fun `a zap that was sent, or counts as on its way, isn't told as a failure`() = runBlocking {
        for (answer in listOf(Result.success("paid"), Result.failure(CancellationException("connection closed")))) {
            val note = ready { answer }
            for ((way, zap) in ways(note)) {
                phone.sentZaps.clear()
                zap.second()
                ended()
                assertEquals("$way $answer", listOf(zap.first), phone.sentZaps.toList())
                assertEquals("$way $answer", emptyList<ZapFailure>(), failures)
            }
            phone.close()
        }
    }

    /** The way the invoice card asks for its zap. */
    private suspend fun fromCard(note: NostrEvent, invoice: String) =
        UnclearInvoices.during(phone.me.pubkeyHex, invoice, ::isUnclearZap) { phone.actions.sendZapAndReport(note, 21_000) }

    @Test fun `a zap whose connection closed counts as sent, and its invoice stays unclear`() = runBlocking {
        val note = ready { Result.failure(CancellationException("connection closed")) }
        val invoice = "lnbc-closed-${note.id}"
        val error = fromCard(note, invoice).exceptionOrNull()
        ended()
        assertTrue("$error", error is ZapUnansweredException)
        assertEquals("counted and announced as before", listOf(note.id), phone.sentZaps.toList())
        assertEquals("not told as a failure", emptyList<ZapFailure>(), failures)
        assertTrue("remembered for this account", UnclearInvoices.has(phone.me.pubkeyHex, invoice))
        assertFalse("not for another account", UnclearInvoices.has(note.pubkey, invoice))
    }

    @Test fun `a zap the wallet said yes to leaves its invoice clear`() = runBlocking {
        val note = ready { Result.success("paid") }
        val invoice = "lnbc-yes-${note.id}"
        assertTrue(fromCard(note, invoice).isSuccess)
        ended()
        assertEquals(listOf(note.id), phone.sentZaps.toList())
        assertFalse(UnclearInvoices.has(phone.me.pubkeyHex, invoice))
    }

    @Test fun `the receipt is still waited for when the zap may have been paid`() = runBlocking {
        for ((code, stays) in mapOf("INTERNAL" to true, "INSUFFICIENT_BALANCE" to false)) {
            val note = ready { Result.failure(NwcRpcError(code, "")) }
            for (way in listOf("post", "poll vote")) {
                relays.closed.clear()
                ways(note).getValue(way).second()
                ended()
                delay(300)
                assertEquals("$way $code", !stays, relays.closed.any { it.second.startsWith("zap-rcpt-") })
            }
            phone.close()
        }
    }

    /** Signs nothing: [answer] is what the app gets instead. */
    private fun without(answer: suspend () -> Nothing): (LocalSigner) -> NostrSigner = { me ->
        object : NostrSigner by me {
            override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent = answer()
        }
    }

    /** What nobody catches closes the app. */
    private suspend fun uncaughtDuring(block: suspend () -> Unit): List<String> {
        val uncaught = ConcurrentLinkedQueue<String>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e.toString() }
        try { block() } finally { Thread.setDefaultUncaughtExceptionHandler(before) }
        return uncaught.toList()
    }

    @Test fun `a zap that breaks before the wallet is asked is told, and the app stays open`() = runBlocking {
        val asked = AtomicInteger()
        for ((error, kind) in listOf(
            SignerRejectedException("rejected") to ZapFailure.Kind.NOT_APPROVED,
            SignerCancelledException("cancelled") to ZapFailure.Kind.NOT_APPROVED,
            IllegalStateException("broken") to ZapFailure.Kind.NOT_STARTED,
            // Only the signer's own waiting ended, not the zap.
            CancellationException("no answer") to ZapFailure.Kind.NOT_STARTED,
        )) {
            val note = ready(without { throw error }) { asked.incrementAndGet(); Result.success("paid") }
            val told = LinkedHashMap<String, List<Pair<String, ZapFailure.Kind>>>()
            var card: Result<Unit>? = null
            // Which way an uncaught error came from is part of the result.
            val uncaught = ways(note).mapValues { (way, zap) ->
                uncaughtDuring {
                    zap.second()
                    ended()
                    told[way] = failures.map { it.id to it.kind }
                    failures.forEach(phone.actions::zapFailureSeen)
                }
            } + ("invoice card" to uncaughtDuring {
                // The card asks from its own scope, and catches nothing either.
                CoroutineScope(SupervisorJob() + Dispatchers.Default).launch { card = phone.actions.sendZapAndReport(note, 21_000) }.join()
                ended()
            })
            assertEquals("what would close the app", emptyMap<String, List<String>>(), uncaught.filterValues { it.isNotEmpty() })
            for ((way, zap) in ways(note)) assertEquals("$way $error", listOf(zap.first to kind), told[way])
            assertEquals("card $error", kind.text, (card?.exceptionOrNull() as? ZapNotStartedException)?.text)
            assertEquals("the card tells its own", emptyList<ZapFailure>(), failures)
            assertEquals("$error", emptyList<String>(), phone.sentZaps.toList())
            phone.close()
        }
        assertEquals("the wallet isn't asked", 0, asked.get())
    }

    @Test fun `a zap the app itself stops isn't told`() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val note = ready(without { waiting.complete(Unit); awaitCancellation() }) { Result.success("paid") }
        phone.actions.sendZap(note, 21_000)
        withTimeout(10_000) { waiting.await() }
        phone.close() // as when the member signs out
        ended()
        assertEquals(emptyList<ZapFailure>(), failures)
        assertEquals(emptyList<String>(), phone.sentZaps.toList())
    }

    @Test fun `a second zap while the first is on its way isn't told as a failure`() = runBlocking {
        val answer = CompletableDeferred<Unit>()
        val note = ready { runBlocking { answer.await() }; Result.success("paid") }
        phone.actions.sendZap(note, 21_000)
        phone.actions.sendZap(note, 21_000)
        assertEquals(ZapFailure.Kind.ON_ITS_WAY, failures.single().kind)
        answer.complete(Unit)
        ended()
        assertEquals(listOf(note.id), phone.sentZaps.toList())
        assertEquals(1, failures.size)
    }

    @Test fun `several failures wait for each other, also when they are alike`() = runBlocking {
        val note = ready { Result.failure(NwcRpcError("PAYMENT_FAILED", "no route")) }
        repeat(2) {
            phone.actions.sendZap(note, 21_000)
            ended()
        }
        assertEquals(2, failures.size)
        val (first, second) = failures
        phone.actions.zapFailureSeen(first)
        assertEquals(listOf(second), failures)
        phone.actions.zapFailureSeen(first) // a second tap on the same OK
        assertEquals(listOf(second), failures)
    }

    // ---- where it's shown ------------------------------------------------------------------------

    private val main = sequenceOf("src/main", "app/src/main").map(::File).first { it.isDirectory }
    private val sources = File(main, "kotlin").walk().filter { it.extension == "kt" }.associate { it.name to it.readText() }
    private fun filesWith(text: String) = sources.filterValues { text in it }.keys

    @Test fun `one place shows it, over every screen`() {
        val navigation = sources.getValue("Navigation.kt")
        val shown = navigation.indexOf("ZapFailureDialog(feedViewModel.socialActions)")
        assertTrue(shown > navigation.indexOf("fun WispNavHost("))
        assertTrue("outside the screens, so it's there on all of them", shown < navigation.indexOf("\n    NavHost("))
        assertEquals("once", shown, navigation.lastIndexOf("ZapFailureDialog("))
        assertEquals(setOf("Navigation.kt", "ZapFailureDialog.kt"), filesWith("ZapFailureDialog("))
    }

    @Test fun `no screen shows it a second time`() {
        assertEquals(
            setOf("SocialActionManager.kt", "FeedViewModel.kt", "ZapFailureDialog.kt", "Navigation.kt", "UserProfileScreen.kt"),
            filesWith("zapFailures"),
        )
        // The profile only takes away its "Sending zap...".
        val profile = sources.getValue("UserProfileScreen.kt")
        assertFalse("R.string.zap_failed" in profile)
        assertEquals(1, Regex("""zapFailures\?\.""").findAll(profile).count())
        assertEquals("only handed to the profile", 1, Regex("""\.zapFailures\b""").findAll(sources.getValue("Navigation.kt")).count())
        // The poll's limits, and the invoice card's own line.
        assertEquals(setOf("SocialActionManager.kt", "FeedScreen.kt", "RichContent.kt"), filesWith("R.string.zap_failed"))
        assertFalse("\"Zap Failed\"" in sources.getValue("Navigation.kt"))
    }

    @Test fun `every screen's zap goes the way that is told`() {
        // Only this class asks the sender for a zap. Every screen goes through it.
        assertEquals(setOf("SocialActionManager.kt"), filesWith("zapSender.sendZap("))
        val actions = sources.getValue("SocialActionManager.kt")
        assertEquals("post or invoice card, profile or message, poll vote", 3, Regex("""zapSender\.sendZap\(""").findAll(actions).count())
        assertEquals("the invoice card's own way", setOf("SocialActionManager.kt", "FeedViewModel.kt"), filesWith("sendZapAndReport("))
    }

    @Test fun `each kind of failure has its own title and text`() {
        val kinds = mapOf(
            Exception("no address") to (R.string.zap_failed to null), // that one's own sentence is shown
            ZapPaymentException(PaymentProblem.NOT_ENOUGH, Exception()) to (R.string.zap_failed to R.string.zap_not_enough),
            ZapPaymentException(PaymentProblem.OVER_LIMIT, Exception()) to (R.string.zap_failed to R.string.payment_over_limit),
            ZapPaymentException(PaymentProblem.NOT_ALLOWED, Exception()) to (R.string.zap_failed to R.string.payment_not_allowed),
            ZapPaymentException(PaymentProblem.NOT_SENT, Exception()) to (R.string.zap_failed to R.string.zap_not_sent),
            ZapPaymentException(PaymentProblem.UNCONFIRMED, Exception()) to (R.string.zap_unconfirmed_title to R.string.zap_unconfirmed),
        )
        for ((error, shown) in kinds) assertEquals(shown, ZapFailure.Kind.of(error).run { title to text })
        // That an earlier zap is on its way doesn't mean one failed.
        assertEquals(R.string.zap_on_its_way_title, ZapFailure.Kind.ON_ITS_WAY.title)
        val dialog = sources.getValue("ZapFailureDialog.kt")
        assertTrue("stringResource(failure.kind.title)" in dialog)
        assertTrue("failure.kind.text?.let { stringResource(it) } ?: failure.message" in dialog)
    }

    /** The card needs a phone. Pinned here: nothing takes back that its zap may have been paid. */
    @Test fun `the invoice card never offers a second zap after an unclear answer`() {
        val card = sources.getValue("RichContent.kt")
        // The rules themselves are in UnclearInvoicesTest.
        assertTrue("val unclear = zapUnconfirmed || UnclearInvoices.has(account, invoice)" in card)
        assertTrue("zapInsteadReady(isExpired, refusal, zapInsteadRefused, unclear && !zapping)" in card)
        assertTrue("during(account, invoice, ::isUnclearZap) { zap(event, amountMsats) }" in card)
        assertTrue("during(account, invoice, ::isUnclearPayment) { onPayInvoice(invoice) }" in card)
        assertTrue("val account = noteActions?.userPubkey" in card)
        assertTrue("invoiceCardLines(errorText, stringResource(PaymentProblem.UNCONFIRMED.paymentText), tellUnclear)" in card)
        assertTrue("val tellUnclear = unclear && !zapping && payState != InvoicePayState.Paying &&" in card)
        assertTrue("if (error.problem == PaymentProblem.UNCONFIRMED) zapUnconfirmed = true" in card)
        assertTrue("var zapUnconfirmed by rememberSaveable(invoice, account)" in card)
        val unanswered = card.substringAfter("error is ZapUnansweredException -> {").substringBefore("}")
        assertTrue("still shown as zapped", "payState = InvoicePayState.Zapped" in unanswered)
        assertTrue("a zap without an answer", "zapUnconfirmed = true" in unanswered)
        assertEquals("only ever set, by an unclear zap, one without an answer and an unclear payment", 3, Regex("""\bzapUnconfirmed = """).findAll(card).count())
        assertEquals(3, Regex("""\bzapUnconfirmed = true""").findAll(card).count())
        val payment = card.substringAfter("paymentProblem(error) == PaymentProblem.UNCONFIRMED) {").substringBefore("}")
        assertTrue("an ordinary payment", "zapUnconfirmed = true" in payment)
        assertTrue("error is ZapNotStartedException -> errorText = ctx.getString(error.text)" in card)
    }

    /** The card needs a phone too. */
    @Test fun `the address card only waits when it has a result to show`() {
        val after = sources.getValue("RichContent.kt").substringAfter("payState = when {\n                            result?.isSuccess == true")
        assertTrue(after.substringBefore("delay(3000)").trimEnd().endsWith("if (payState != LnurlPayState.Idle) {"))
    }
}
