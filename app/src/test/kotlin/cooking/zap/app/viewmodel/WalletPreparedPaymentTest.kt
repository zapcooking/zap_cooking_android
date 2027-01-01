package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import breez_sdk_spark.BitcoinAddressDetails
import breez_sdk_spark.BreezSdk
import breez_sdk_spark.GetInfoRequest
import breez_sdk_spark.GetInfoResponse
import breez_sdk_spark.Payment
import breez_sdk_spark.PaymentRequest
import breez_sdk_spark.PaymentStatus
import breez_sdk_spark.PrepareSendPaymentRequest
import breez_sdk_spark.PrepareSendPaymentResponse
import breez_sdk_spark.SendOnchainFeeQuote
import breez_sdk_spark.SendOnchainSpeedFeeQuote
import breez_sdk_spark.SendPaymentMethod
import breez_sdk_spark.SendPaymentRequest
import breez_sdk_spark.SendPaymentResponse
import cooking.zap.app.R
import cooking.zap.app.repo.OnchainPayment
import cooking.zap.app.repo.PreparedPayment
import cooking.zap.app.repo.SparkRepository
import cooking.zap.app.repo.WalletMode
import cooking.zap.app.repo.WalletModeRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The wallet's send pages with the real [WalletViewModel] and [SparkRepository] and a made-up
 * Spark wallet: it answers when the test says so, and writes down what it was told to send.
 * No network, no real wallet, and a send ends as a failure unless the test says otherwise.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WalletPreparedPaymentTest {
    private val ownWork = OwnWork(this)
    private val answers = Collections.synchronizedList(mutableListOf<CompletableDeferred<Boolean>>())
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val files = HashMap<String, SharedPreferences>()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
    }
    private val a = "lnbc-made-up-a"
    private val b = "lnbc-made-up-b"
    private val x = "bc1q" + "x".repeat(38)
    private val y = "bc1q" + "y".repeat(38)
    private lateinit var spark: MadeUpSpark

    /** What is said elsewhere. A send that ends as an error may still have been paid. */
    private fun told(works: Boolean) = if (works) R.string.wallet_onchain_payment_sent else R.string.payment_unconfirmed_elsewhere
    private lateinit var vm: WalletViewModel
    private val elsewhere = Channel<Int>(Channel.UNLIMITED)

    /** Prepares and sends as told by the test. Made without its constructor, which loads the real wallet. */
    private open class MadeUpSpark : BreezSdk(breez_sdk_spark.NoPointer) {
        lateinit var prepares: MutableList<String>
        lateinit var sent: MutableList<String>
        lateinit var made: MutableMap<Any, String>
        lateinit var held: ConcurrentHashMap<String, CompletableDeferred<Boolean>>

        override suspend fun prepareSendPayment(request: PrepareSendPaymentRequest): PrepareSendPaymentResponse {
            val to = (request.paymentRequest as PaymentRequest.Input).input
            val what = listOfNotNull(to, request.amount).joinToString(" ")
            prepares.add(what)
            // Like the real one, it doesn't stop when it is cancelled.
            val works = held[what]?.let { withContext(NonCancellable) { it.await() } } ?: true
            check(works) { "made up" }
            val method = if (request.amount == null) blank(SendPaymentMethod.Bolt11Invoice::class.java) else {
                val fee = SendOnchainSpeedFeeQuote(1u, 2u)
                SendPaymentMethod.BitcoinAddress(
                    blank(BitcoinAddressDetails::class.java), SendOnchainFeeQuote("quote", 0u, fee, fee, fee, false)
                )
            }
            return blank(PrepareSendPaymentResponse::class.java).also {
                PrepareSendPaymentResponse::class.java.getDeclaredField("paymentMethod")
                    .apply { isAccessible = true }.set(it, method)
                made[it] = what
            }
        }

        override suspend fun sendPayment(request: SendPaymentRequest): SendPaymentResponse {
            val what = made.getValue(request.prepareResponse)
            sent.add(what)
            check(held["send $what"]?.await() ?: false) { "made up" }
            return blank(SendPaymentResponse::class.java).also { put(it, "payment", paid) }
        }

        lateinit var paid: Any
        @Volatile var balanceAsked = 0
        override suspend fun getInfo(request: GetInfoRequest): GetInfoResponse {
            balanceAsked++
            error("made up")
        }
    }

    @Before fun up() {
        Dispatchers.setMain(main)
        spark = blank(MadeUpSpark::class.java).apply {
            prepares = Collections.synchronizedList(mutableListOf())
            sent = Collections.synchronizedList(mutableListOf())
            made = Collections.synchronizedMap(IdentityHashMap())
            held = ConcurrentHashMap()
            paid = blank(Payment::class.java).also { put(it, "id", "made up"); put(it, "status", PaymentStatus.COMPLETED) }
        }
        val repo = blank(SparkRepository::class.java)
        put(repo, "sdk", spark)
        put(repo, "_statusLog", MutableSharedFlow<String>(extraBufferCapacity = 32))

        vm = blank(WalletViewModel::class.java)
        put(vm, "impl", get(object : ViewModel() {}, "impl", ViewModel::class.java), ViewModel::class.java)
        for (field in WalletViewModel::class.java.declaredFields) {
            if (field.type == MutableStateFlow::class.java) put(vm, field.name, MutableStateFlow<Any?>(null))
        }
        put(vm, "sparkRepo", repo)
        put(vm, "_resultsElsewhere", elsewhere)
        put(vm, "walletModeRepo", WalletModeRepository(app))
        put(vm, "pageStack", mutableListOf<WalletPage>(WalletPage.Home))
        vm.isOnScreen = true
        put(vm, "preparedInvoice", PreparedPayment<String, Pair<Long?, Any>>())
        put(vm, "preparedOnchain", PreparedPayment<OnchainPayment, Pair<SparkRepository.OnchainFeeQuote, Any>>())
        flow("_walletMode").value = WalletMode.SPARK
        flow("_currentPage").value = WalletPage.Home
        flow("_feeState").value = FeeState.Idle
        flow("_isLoading").value = false
        flow("_onchainFeeLoading").value = false
    }

    @After fun down() {
        ownWork.of(vm)
        ownWork.cancel()
        answers.forEach { it.complete(false) } // the ones a test never gave
        ownWork.endThenResetMain()
        main.close()
    }

    // ---- Lightning -----------------------------------------------------------

    @Test fun `an ordinary payment sends what was prepared for it, once`() = test {
        open(a)
        until { flow("_feeState").value is FeeState.Estimated }
        ui { vm.payInvoice(a); vm.payInvoice(a) }
        until { page() is WalletPage.SendResult }
        settle()
        assertEquals(listOf(a), spark.sent)
        assertEquals(listOf(a), spark.prepares)
        assertNull(heldInvoice(a))
    }

    @Test fun `a late fee for one invoice changes nothing on another`() = test {
        val lateA = hold(a)
        val lateB = hold(b)
        open(a)
        until { a in spark.prepares }
        ui { vm.navigateBack() }
        open(b)
        until { b in spark.prepares }
        lateA.complete(true)
        settle()
        assertEquals(FeeState.Loading, flow("_feeState").value)
        lateB.complete(true)
        until { flow("_feeState").value is FeeState.Estimated }
        ui { vm.payInvoice(b) }
        until { page() is WalletPage.SendResult }
        assertEquals(listOf(b), spark.sent)
    }

    @Test fun `after leaving by the Wallet tab, an invoice without a fee is prepared again`() = test {
        open(a)
        until { flow("_feeState").value is FeeState.Estimated }
        ui { vm.navigateHome() }
        assertEquals(FeeState.Idle, flow("_feeState").value)
        hold(b).complete(false)
        open(b)
        until { flow("_feeState").value == FeeState.Unavailable }
        spark.held.clear()
        ui { vm.payInvoice(b) }
        until { page() is WalletPage.SendResult }
        assertEquals(listOf(b), spark.sent)
        assertEquals(listOf(a, b, b), spark.prepares)
    }

    @Test fun `only the invoice on the page is paid`() = test {
        open(a)
        until { flow("_feeState").value is FeeState.Estimated }
        ui { vm.payInvoice(b) }
        settle()
        assertEquals(emptyList<String>(), spark.sent)
        assertTrue(page() is WalletPage.SendConfirm)
    }

    @Test fun `a wallet that prepares nothing leaves nothing of an earlier one`() = test {
        open(a)
        until { heldInvoice(a) != null }
        flow("_walletMode").value = WalletMode.NWC
        ui { vm.prepareFee(a) }
        assertEquals(FeeState.Unavailable, flow("_feeState").value)
        assertNull(heldInvoice(a))
    }

    // ---- on-chain ------------------------------------------------------------

    @Test fun `an ordinary on-chain payment sends what was prepared for it, once`() = test {
        quote(x, 1000)
        until { flow("_onchainFeeQuote").value != null }
        assertEquals(false, flow("_onchainFeeLoading").value)
        ui { vm.continueToOnchainConfirm(x, 1000) }
        assertTrue(page() is WalletPage.OnchainSendConfirm)
        ui { vm.sendOnchain(x, 1000); vm.sendOnchain(x, 1000) }
        until { page() is WalletPage.OnchainSendResult }
        settle()
        assertEquals(listOf("$x 1000"), spark.sent)

        // Back on the amount page, a new fee has to be asked for.
        ui { vm.navigateBack() }
        assertTrue(page() is WalletPage.OnchainSendAmount)
        assertNull(flow("_onchainFeeQuote").value)
        ui { vm.continueToOnchainConfirm(x, 1000); vm.sendOnchain(x, 1000) }
        settle()
        assertEquals(listOf("$x 1000"), spark.sent)
    }

    @Test fun `an amount changed while the fee loads needs its own fee`() = test {
        val late = hold("$x 1000")
        quote(x, 1000)
        until { "$x 1000" in spark.prepares }
        type("2000")
        assertEquals(false, flow("_onchainFeeLoading").value)
        late.complete(true)
        settle()
        assertNull(flow("_onchainFeeQuote").value)
        ui { vm.continueToOnchainConfirm(x, 2000) }
        assertTrue(page() is WalletPage.OnchainSendAmount)
    }

    @Test fun `an address changed while the fee loads needs its own fee`() = test {
        val late = hold("$x 1000")
        quote(x, 1000)
        until { "$x 1000" in spark.prepares }
        ui { vm.processInput(y) }
        type("1000")
        late.complete(true)
        settle()
        assertNull(flow("_onchainFeeQuote").value)
        ui { vm.continueToOnchainConfirm(y, 1000) }
        assertTrue(page() is WalletPage.OnchainSendAmount)

        ui { vm.prepareOnchainSend(y, 1000) }
        until { flow("_onchainFeeQuote").value != null }
        ui { vm.continueToOnchainConfirm(y, 1000); vm.sendOnchain(y, 1000) }
        until { page() is WalletPage.OnchainSendResult }
        assertEquals(listOf("$y 1000"), spark.sent)
    }

    @Test fun `a fee for another address or amount doesn't lead to the confirm page`() = test {
        for ((address, sats) in listOf(x to 2000L, y to 1000L)) {
            quote(x, 1000)
            until { flow("_onchainFeeQuote").value != null }
            ui { vm.continueToOnchainConfirm(address, sats) }
            assertTrue(page() is WalletPage.OnchainSendAmount)
            assertNull(flow("_onchainFeeQuote").value)
        }
    }

    @Test fun `what was prepared for another address or amount isn't sent from the confirm page`() = test {
        for ((address, sats) in listOf(x to 2000L, y to 1000L)) {
            quote(x, 1000)
            until { flow("_onchainFeeQuote").value != null }
            ui {
                vm.continueToOnchainConfirm(x, 1000)
                vm.sendOnchain(address, sats)
            }
            assertTrue(page() is WalletPage.OnchainSendAmount)
            settle()
            assertEquals(emptyList<String>(), spark.sent)
        }
    }

    @Test fun `asking for a fee again drops the one shown`() = test {
        quote(x, 1000)
        until { flow("_onchainFeeQuote").value != null }
        hold("$x 1000").complete(false)
        ui { vm.prepareOnchainSend(x, 1000) }
        until { flow("_onchainError").value != null }
        assertNull(flow("_onchainFeeQuote").value)
        assertEquals(false, flow("_onchainFeeLoading").value)
    }

    // ---- a payment that ends after its page was left ---------------------------

    @Test fun `a payment that ends on another invoice's page leaves it alone, and that one can be paid`() = test {
        for (works in listOf(true, false)) {
            spark.sent.clear()
            val asked = spark.balanceAsked
            val answer = hold("send $a")
            open(a)
            until { flow("_feeState").value is FeeState.Estimated }
            ui { vm.payInvoice(a) }
            until { a in spark.sent }
            ui { vm.navigateHome() }
            open(b)
            until { flow("_feeState").value is FeeState.Estimated }
            answer.complete(works)
            assertEquals(told(works), elsewhere.receive())
            settle()
            assertEquals(b, (page() as WalletPage.SendConfirm).invoice)
            assertEquals(if (works) 1 else 0, spark.balanceAsked - asked)

            ui { vm.payInvoice(b) }
            until { page() is WalletPage.SendResult }
            assertEquals(listOf(a, b), spark.sent)
            assertTrue(elsewhere.isEmpty)
            ui { vm.navigateHome() }
        }
    }

    @Test fun `an on-chain payment that ends on another one's page leaves it alone, and that one can be paid`() = test {
        for (works in listOf(true, false)) {
            spark.sent.clear()
            val asked = spark.balanceAsked
            val answer = hold("send $x 1000")
            confirm(x, 1000)
            ui { vm.sendOnchain(x, 1000) }
            until { "$x 1000" in spark.sent }
            ui { vm.navigateHome() }
            confirm(y, 2000)
            answer.complete(works)
            assertEquals(told(works), elsewhere.receive())
            settle()
            assertEquals(y, (page() as WalletPage.OnchainSendConfirm).address)
            // Once for the wallet's own record, and once for the balance the pages show.
            assertEquals(if (works) 2 else 0, spark.balanceAsked - asked)
            assertEquals(false, flow("_isLoading").value)

            ui { vm.sendOnchain(y, 2000) }
            until { page() is WalletPage.OnchainSendResult }
            assertEquals(listOf("$x 1000", "$y 2000"), spark.sent)
            assertTrue(elsewhere.isEmpty)
            ui { vm.navigateHome() }
        }
    }

    @Test fun `a balance that can't be read after a payment leaves the wallet as it is`() = test {
        // The made-up wallet never gives its balance.
        val shown = WalletState.Connected(5_000)
        flow("_walletState").value = shown
        hold("send $a").complete(true)
        open(a)
        until { flow("_feeState").value is FeeState.Estimated }
        var asked = spark.balanceAsked
        ui { vm.payInvoice(a) }
        until { page() is WalletPage.SendResult && spark.balanceAsked > asked }
        settle()
        assertEquals(shown, flow("_walletState").value)

        ui { vm.navigateHome() }
        asked = spark.balanceAsked
        hold("send $x 1000").complete(true)
        confirm(x, 1000)
        ui { vm.sendOnchain(x, 1000) }
        until { page() is WalletPage.OnchainSendResult && spark.balanceAsked == asked + 2 }
        settle()
        assertEquals(shown, flow("_walletState").value)

        // Asked for by the member, it still says so.
        ui { vm.refreshBalance() }
        until { flow("_walletState").value is WalletState.Error }
    }

    @Test fun `going back while an on-chain payment is sent still says how it ended`() = test {
        val answer = hold("send $x 1000")
        confirm(x, 1000)
        ui { vm.sendOnchain(x, 1000) }
        until { "$x 1000" in spark.sent }
        ui { vm.navigateBack() }
        answer.complete(true)
        assertEquals(told(true), elsewhere.receive())
        assertTrue(page() is WalletPage.OnchainSendAmount)
    }

    @Test fun `a payment that ends while the member is on another screen says so once`() = test {
        for (works in listOf(true, false)) for (onScreen in listOf(false, true)) {
            val what = "works=$works, wallet on screen=$onScreen"
            val told = if (onScreen) emptyList() else listOf(told(works))
            spark.sent.clear()
            val lightning = hold("send $a")
            open(a)
            until { flow("_feeState").value is FeeState.Estimated }
            ui { vm.payInvoice(a) }
            until { a in spark.sent }
            ui { vm.isOnScreen = onScreen }
            lightning.complete(works)
            until { page() is WalletPage.SendResult }
            settle()
            assertEquals("Lightning, $what", told, generateSequence { elsewhere.tryReceive().getOrNull() }.toList())
            assertEquals(works, (page() as WalletPage.SendResult).success)
            ui { vm.isOnScreen = true; vm.navigateHome() }

            val onchain = hold("send $x 1000")
            confirm(x, 1000)
            ui { vm.sendOnchain(x, 1000) }
            until { "$x 1000" in spark.sent }
            ui { vm.isOnScreen = onScreen }
            onchain.complete(works)
            until { page() is WalletPage.OnchainSendResult }
            settle()
            assertEquals("on-chain, $what", told, generateSequence { elsewhere.tryReceive().getOrNull() }.toList())
            assertEquals(works, (page() as WalletPage.OnchainSendResult).success)
            ui { vm.isOnScreen = true; vm.navigateHome() }
        }
    }

    @Test fun `a payment the wallet gives back as failed isn't shown as sent`() = test {
        val repo = get(vm, "sparkRepo") as SparkRepository
        for (status in PaymentStatus.entries) {
            val sent = status != PaymentStatus.FAILED // a pending one may still arrive
            put(spark.paid, "status", status)
            hold("send $a").complete(true)
            hold("send $x 1000").complete(true)

            open(a)
            until { flow("_feeState").value is FeeState.Estimated }
            ui { vm.payInvoice(a) }
            until { page() is WalletPage.SendResult }
            val problem = if (sent) null else R.string.payment_not_sent
            assertEquals("Lightning, $status", problem, (page() as WalletPage.SendResult).problem)
            ui { vm.navigateHome() }

            confirm(x, 1000)
            ui { vm.sendOnchain(x, 1000) }
            until { page() is WalletPage.OnchainSendResult }
            assertEquals("on-chain, $status", problem, (page() as WalletPage.OnchainSendResult).problem)
            ui { vm.navigateHome() }

            // Zaps, the invoice card, offers and the note review pay this way.
            assertEquals("from elsewhere, $status", sent, repo.payInvoice(a).isSuccess)
        }
    }

    @Test fun `an error while it was sending doesn't say it wasn't paid`() = test {
        open(a)
        until { flow("_feeState").value is FeeState.Estimated }
        ui { vm.payInvoice(a) } // "made up", from the send
        until { page() is WalletPage.SendResult }
        assertEquals(WalletPage.SendResult(R.string.payment_unconfirmed), page())
        ui { vm.navigateHome() }
        confirm(x, 1000)
        ui { vm.sendOnchain(x, 1000) }
        until { page() is WalletPage.OnchainSendResult }
        assertEquals(WalletPage.OnchainSendResult(null, R.string.payment_unconfirmed), page())
    }

    @Test fun `a result goes on its own page under the one on top`() = test {
        val answer = hold("send $a")
        open(a)
        until { flow("_feeState").value is FeeState.Estimated }
        ui { vm.payInvoice(a) }
        until { a in spark.sent }
        ui { vm.navigateTo(WalletPage.Transactions) }
        answer.complete(true)
        settle()
        assertEquals(WalletPage.Transactions, page())
        ui { vm.navigateBack() }
        assertEquals(true, (page() as WalletPage.SendResult).success)
        assertTrue(elsewhere.isEmpty)
    }

    @Test fun `the same invoice opened and paid again keeps its own page`() = test {
        val first = hold("send $a")
        open(a)
        until { flow("_feeState").value is FeeState.Estimated }
        ui { vm.payInvoice(a) }
        until { spark.sent.size == 1 }
        settle()
        ui { vm.navigateHome() }
        val second = hold("send $a")
        open(a)
        until { flow("_feeState").value is FeeState.Estimated }
        ui { vm.payInvoice(a) }
        until { spark.sent.size == 2 }
        first.complete(false)
        assertEquals(told(false), elsewhere.receive())
        assertTrue(page() is WalletPage.Sending)
        second.complete(true)
        until { page() is WalletPage.SendResult }
        assertEquals(true, (page() as WalletPage.SendResult).success)
    }

    // ---- leaving, and another wallet ------------------------------------------

    @Test fun `every way of leaving a send page drops what was prepared`() = test {
        for (leave in listOf<() -> Unit>({ vm.navigateBack() }, { vm.navigateHome() })) {
            open(a)
            until { heldInvoice(a) != null }
            ui(leave)
            assertNull(heldInvoice(a))
            assertEquals(FeeState.Idle, flow("_feeState").value)

            quote(x, 1000)
            until { heldOnchain(x, 1000) != null }
            ui(leave)
            assertNull(heldOnchain(x, 1000))
            assertNull(flow("_onchainFeeQuote").value)
        }
    }

    @Test fun `another wallet never gets what this one prepared`() = test {
        val changes = listOf<() -> Unit>(
            { vm.suspendForAccountSwitch() }, { vm.deleteWallet() }, { vm.disconnectWallet() }, ::clearedForAnother
        )
        for (change in changes) {
            flow("_walletMode").value = WalletMode.SPARK
            open(a)
            until { heldInvoice(a) != null }
            ui { vm.prepareOnchainSend(x, 1000) }
            until { heldOnchain(x, 1000) != null }
            // Without a mode these don't reach for a stored wallet, which there is none of here.
            flow("_walletMode").value = WalletMode.NONE
            ui(change)
            assertNull(heldInvoice(a))
            assertNull(heldOnchain(x, 1000))
            assertNull(flow("_onchainFeeQuote").value)
        }
    }

    // ---- helpers -------------------------------------------------------------

    private fun test(body: suspend () -> Unit) = runBlocking { withTimeout(30_000) { body() } }
    private suspend fun ui(act: () -> Unit) = withContext(main) { act() }
    private suspend fun until(what: () -> Boolean) = withTimeout(5_000) { while (!ask(what)) delay(5) }
    private suspend fun ask(what: () -> Boolean) = withContext(main) { what() }
    /** Long enough for something that shouldn't happen to happen. */
    private suspend fun settle() = delay(150)

    private fun hold(what: String) = CompletableDeferred<Boolean>().also { spark.held[what] = it; answers += it }

    /** What the confirm page does when it opens. */
    private suspend fun open(invoice: String) = ui {
        vm.navigateTo(WalletPage.SendConfirm(invoice, 1, null, null))
        vm.prepareFee(invoice)
    }

    /** What the member does up to the on-chain confirm page. */
    private suspend fun confirm(address: String, sats: Long) {
        quote(address, sats)
        until { flow("_onchainFeeQuote").value != null }
        ui { vm.continueToOnchainConfirm(address, sats) }
    }

    /** What the member does up to "Get Fee Quote". */
    private suspend fun quote(address: String, sats: Long) {
        ui { vm.processInput(address) }
        type(sats.toString())
        ui { vm.prepareOnchainSend(address, sats) }
    }

    /** What the amount field does with each change. */
    private suspend fun type(amount: String) = ui {
        vm.setSendAmount(amount)
        vm.clearOnchainQuote()
    }

    /** What restoring or making a wallet calls before the new one is used. */
    private fun clearedForAnother() {
        WalletViewModel::class.java.getDeclaredMethod("clearWalletDisplayState").apply { isAccessible = true }.invoke(vm)
    }

    private fun page() = flow("_currentPage").value

    @Suppress("UNCHECKED_CAST")
    private fun flow(name: String) = get(vm, name) as MutableStateFlow<Any?>

    @Suppress("UNCHECKED_CAST")
    private fun heldInvoice(invoice: String) = (get(vm, "preparedInvoice") as PreparedPayment<Any, Any>).find(invoice)

    @Suppress("UNCHECKED_CAST")
    private fun heldOnchain(address: String, sats: Long) =
        (get(vm, "preparedOnchain") as PreparedPayment<Any, Any>).find(OnchainPayment(address, sats))
}

private fun get(from: Any, name: String, type: Class<*> = from.javaClass): Any? =
    type.getDeclaredField(name).apply { isAccessible = true }.get(from)

private fun put(on: Any, name: String, value: Any?, type: Class<*> = on.javaClass) =
    type.getDeclaredField(name).apply { isAccessible = true }.set(on, value)

/** An instance whose constructor didn't run, for classes that can't be made in a unit test. */
@Suppress("UNCHECKED_CAST")
private fun <T> blank(type: Class<T>): T {
    val unsafe = Class.forName("sun.misc.Unsafe")
    val it = unsafe.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    return unsafe.getMethod("allocateInstance", Class::class.java).invoke(it, type) as T
}
