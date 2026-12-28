package cooking.zap.app.repo

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.nostr.Bolt11
import cooking.zap.app.nostr.InvoiceAmountCheck
import cooking.zap.app.nostr.InvoiceMismatchException
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.MadeUpInvoice
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.Nip57
import cooking.zap.app.nostr.NofferData
import cooking.zap.app.nostr.NofferPricing
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.viewmodel.FakeSharedPreferences
import cooking.zap.app.viewmodel.lightningAddressConfirmPage
import cooking.zap.app.viewmodel.offerConfirmPage
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The app pays an invoice only when it is for exactly the amount asked for. Every invoice,
 * server and wallet here is made up, and nothing reaches the network.
 */
class InvoiceAmountTest {
    private val message = "The invoice amount didn't match. Nothing was paid."
    private val exact = MadeUpInvoice.exact
    private val address = "cook@lnurl.test"

    /** What the wallet was asked to pay. */
    private val paid = mutableListOf<String>()
    private val pay: suspend (String) -> Result<String> = { paid += it; Result.success("paid") }

    /** What the Lightning address server was asked for. */
    private val asked = mutableListOf<String>()

    private fun server(invoice: String, min: Long = 1_000, max: Long = 100_000_000_000) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            asked += url.encodedPath
            val body = if (url.encodedPath == "/pay") """{"pr":${JsonPrimitive(invoice)}}""" else
                """{"callback":"https://${url.host}/pay","allowsNostr":true,"minSendable":$min,"maxSendable":$max}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()

    private fun assertRefused(name: String, result: Result<*>) {
        assertTrue("$name: ${result.exceptionOrNull()}", result.exceptionOrNull() is InvoiceMismatchException)
        assertEquals(name, message, result.exceptionOrNull()?.message)
        assertEquals("$name was paid", emptyList<String>(), paid)
    }

    // ---- the check itself -----------------------------------------------------

    @Test fun `an invoice for the amount passes in any usual form`() {
        for (invoice in listOf(exact, exact.uppercase(), "lightning:$exact", "LIGHTNING:${exact.uppercase()}", MadeUpInvoice.make("210000p"))) {
            assertTrue(invoice, InvoiceAmountCheck.passes(invoice, 21_000))
        }
    }

    @Test fun `any other invoice is refused`() {
        for ((name, invoice) in MadeUpInvoice.refused) {
            assertFalse(name, InvoiceAmountCheck.passes(invoice, 21_000))
        }
        assertFalse(InvoiceAmountCheck.passes(MadeUpInvoice.make("0n"), 0))
        assertFalse(InvoiceAmountCheck.passes(exact, -21_000))
    }

    @Test fun `each unit is read exactly`() {
        val amounts = mapOf(
            "1m" to 100_000_000L, "2500u" to 250_000_000L, "210n" to 21_000L, "210010p" to 21_001L, "1" to 100_000_000_000L,
        )
        for ((amount, msats) in amounts) assertEquals(amount, msats, Bolt11.decode(MadeUpInvoice.make(amount))?.amountMsats)
        assertEquals(Bolt11.MAX_SATS, Bolt11.decode(MadeUpInvoice.make("21000000"))?.amountSats)
        for (amount in listOf("210001p", "21000001", "92233720368547758", "99999999999999999999")) {
            assertNull(amount, Bolt11.decode(MadeUpInvoice.make(amount)))
        }
        val none = Bolt11.decode(MadeUpInvoice.make(""))!!
        assertNull(none.amountMsats)
        assertNull(none.amountSats)
    }

    @Test fun `only an amount there can be is asked for`() {
        assertEquals(21_000L, InvoiceAmountCheck.askedMsats(21))
        for (sats in listOf(0L, -21L, Bolt11.MAX_SATS + 1, 18_446_744_073_709_552L, Long.MAX_VALUE)) {
            assertNull("$sats", InvoiceAmountCheck.askedMsats(sats))
        }
    }

    // ---- zaps -----------------------------------------------------------------

    private val files = HashMap<String, SharedPreferences>()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
        override fun getApplicationContext(): Context = this
    }
    private val recipient = Keys.generate().pubkey.toHex()
    private val eventId = "e".repeat(64)
    private val relayLists = RelayListRepository(app)
    private val keys = KeyRepository(FakeSharedPreferences()) { app.getSharedPreferences(it, 0) }
        .apply { saveKeypair(Keys.generate()) }

    private val wallet = object : WalletProvider {
        override val balance = MutableStateFlow<Long?>(null)
        override val isConnected = MutableStateFlow(true)
        override val statusLog = MutableSharedFlow<String>()
        override val paymentReceived = MutableSharedFlow<Long>()
        override val transactionsChanged = MutableSharedFlow<Unit>()
        override fun hasConnection() = true
        override fun connect() {}
        override fun disconnect() {}
        override suspend fun fetchBalance(): Result<Long> = Result.success(0)
        override suspend fun payInvoice(bolt11: String): Result<String> = pay(bolt11)
        override suspend fun makeInvoice(amountMsats: Long, description: String, expirySecs: Int): Result<String> =
            Result.failure(UnsupportedOperationException())
        override suspend fun listTransactions(limit: Int, offset: Int): Result<List<WalletTransaction>> = Result.success(emptyList())
    }

    private fun zapSender(server: OkHttpClient) =
        ZapSender(keys, { wallet }, RelayPool(), relayLists, server, InterfacePreferences(app))

    @Test fun `a zap pays the exact invoice once`() = runBlocking {
        for (sats in listOf(1L, 21L, 1_000L, 1_000_000L)) {
            paid.clear()
            val invoice = MadeUpInvoice.make("${sats * 10}n", hash = 'h')
            val result = zapSender(server(invoice)).sendZap(address, recipient, eventId, sats * 1000)
            assertTrue("$sats: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals("$sats", listOf(invoice), paid)
            assertEquals(recipient, ZapSender.getZapRecipient(Bolt11.decode(invoice)!!.paymentHash!!))
        }
    }

    @Test fun `a zap never pays another invoice`() = runBlocking {
        for ((name, invoice) in MadeUpInvoice.refused) {
            asked.clear()
            assertRefused(name, zapSender(server(invoice)).sendZap(address, recipient, eventId, 21_000))
            assertEquals("asked again: $name", 1, asked.count { it == "/pay" })
            Bolt11.decode(invoice)?.paymentHash?.let { assertNotEquals(name, recipient, ZapSender.getZapRecipient(it)) }
        }
    }

    @Test fun `every kind of zap follows the rule`() = runBlocking {
        relayLists.updateDmRelaysFromEvent(
            NostrEvent("", recipient, 1, Nip51.KIND_DM_RELAYS, listOf(listOf("relay", "wss://inbox.example.com")), "", ""),
        )
        suspend fun send(kind: String, invoice: String) = zapSender(server(invoice)).run {
            when (kind) {
                "anonymous" -> sendZap(address, recipient, eventId, 21_000, isAnonymous = true)
                "private" -> sendZap(address, recipient, eventId, 21_000, isPrivate = true, eventCreatedAt = 1)
                "poll vote" -> sendZap(address, recipient, eventId, 21_000, extraTags = listOf(listOf("poll_option", "1")))
                else -> sendZap(address, recipient, null, 21_000)
            }
        }
        for (kind in listOf("anonymous", "private", "poll vote", "profile")) {
            paid.clear()
            assertRefused(kind, send(kind, MadeUpInvoice.make("21m")))
            val result = send(kind, exact)
            assertTrue("$kind: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(kind, listOf(exact), paid)
        }
    }

    @Test fun `a zap of nothing asks nobody`() = runBlocking {
        for (msats in listOf(0L, -21_000L, Long.MAX_VALUE)) {
            assertTrue(zapSender(server(exact)).sendZap(address, recipient, eventId, msats).exceptionOrNull() is ZapRefusedException)
        }
        assertEquals(emptyList<String>(), asked)
        assertEquals(emptyList<String>(), paid)
    }

    // ---- lightning addresses --------------------------------------------------

    @Test fun `a lightning address in a note is paid only the exact invoice`() = runBlocking {
        val callback = "https://lnurl.test/pay"
        assertTrue(payLnurl(callback, 21, server(exact), pay).isSuccess)
        assertEquals(listOf(exact), paid)
        paid.clear()
        for ((name, invoice) in MadeUpInvoice.refused) {
            assertRefused(name, payLnurl(callback, 21, server(invoice), pay))
        }
        asked.clear()
        for (sats in listOf(0L, -21L, Long.MAX_VALUE)) assertRefused("$sats", payLnurl(callback, sats, server(exact), pay))
        assertRefused("no amount asked", Nip57.fetchSimpleInvoice(callback, 0, server(exact)))
        assertEquals(emptyList<String>(), asked)
    }

    @Test fun `the wallet's confirm page opens only for the exact invoice`() = runBlocking {
        val page = lightningAddressConfirmPage(address, 21, server(exact)).getOrThrow()
        assertEquals(exact, page.invoice)
        assertEquals(21L, page.amountSats)
        for ((name, invoice) in MadeUpInvoice.refused) {
            assertRefused(name, lightningAddressConfirmPage(address, 21, server(invoice)))
        }
        asked.clear()
        val range = lightningAddressConfirmPage(address, 21, server(exact, min = 50_000, max = 90_000))
        assertEquals("Amount out of range: 50-90 sats", range.exceptionOrNull()?.message)
        assertFalse("/pay" in asked)
    }

    // ---- offers ---------------------------------------------------------------

    private fun offer(pricing: NofferPricing, price: Long? = 21, currency: String? = null) =
        NofferData("c".repeat(64), "wss://relay.example.com", "jam", pricing, price, currency, "noffer1jam")

    private suspend fun payOffer(offer: NofferData, typed: Long?, invoice: String) =
        payOffer(offer, typed, { asked += "invoice"; invoice }, pay)

    @Test fun `an offer with a typed amount is paid exactly that`() = runBlocking {
        // The price the offer hints at doesn't matter once an amount is typed.
        val offer = offer(NofferPricing.SPONTANEOUS, price = 5)
        assertTrue(payOffer(offer, 21, exact) is OfferStep.Paid)
        assertEquals(listOf(exact), paid)
        assertEquals(offer.pubkey, ZapSender.getZapRecipient(Bolt11.decode(exact)!!.paymentHash!!))
        paid.clear()
        for ((name, invoice) in MadeUpInvoice.refused) {
            assertRefused(name, runCatching { payOffer(offer, 21, invoice) })
            assertRefused(name, runCatching { offerConfirmPage(offer, 21, invoice, null) })
        }
        asked.clear()
        assertRefused("nothing", runCatching { payOffer(offer, 0, exact) })
        assertEquals(emptyList<String>(), asked)
        assertEquals(21L, offerConfirmPage(offer, 21, exact, null).amountSats)
    }

    @Test fun `an offer at the price shown is paid at once`() = runBlocking {
        for (currency in listOf(null, "", "sats", "SAT")) {
            paid.clear()
            val step = payOffer(offer(NofferPricing.FIXED, currency = currency), null, exact)
            assertTrue("$currency", step is OfferStep.Paid)
            assertEquals("$currency", listOf(exact), paid)
        }
    }

    @Test fun `an offer at another price asks first`() = runBlocking {
        val shown = mapOf(
            "another price" to offer(NofferPricing.FIXED, price = 20),
            "no price" to offer(NofferPricing.FIXED, price = null),
            "a price of nothing" to offer(NofferPricing.VARIABLE, price = 0),
            "another currency" to offer(NofferPricing.VARIABLE, currency = "USD"),
        )
        for ((name, offer) in shown) {
            paid.clear()
            assertEquals(name, OfferStep.Ask(OfferInvoice(exact, 21_000)), payOffer(offer, null, exact))
            assertEquals(name, emptyList<String>(), paid)
            payOfferInvoice(offer, OfferInvoice(exact, 21_000), pay)
            assertEquals(name, listOf(exact), paid)
        }
        paid.clear()
        for ((name, invoice) in MadeUpInvoice.otherAmounts) {
            val msats = Bolt11.decode(invoice)!!.amountMsats!!
            assertEquals(name, OfferStep.Ask(OfferInvoice(invoice, msats)), payOffer(offer(NofferPricing.FIXED), null, invoice))
        }
        assertEquals(emptyList<String>(), paid)
    }

    @Test fun `an offer's invoice without a readable amount is refused, not asked about`() = runBlocking {
        for ((name, invoice) in MadeUpInvoice.unreadable) {
            assertRefused(name, runCatching { payOffer(offer(NofferPricing.FIXED), null, invoice) })
            assertRefused(name, runCatching { offerConfirmPage(offer(NofferPricing.FIXED), null, invoice, null) })
        }
    }

    @Test fun `for a variable offer the typed amount is only a guide`() {
        val variable = offer(NofferPricing.VARIABLE, price = null)
        val page = offerConfirmPage(variable, 100, MadeUpInvoice.make("1200n"), null)
        assertEquals(120L, page.amountSats)
        assertEquals("You entered 100 sats, but the invoice is for 120 sats.", page.amountNote)
        assertNull(offerConfirmPage(variable, 21, exact, null).amountNote)

        for ((name, invoice) in MadeUpInvoice.otherAmounts) {
            val note = offerConfirmPage(variable, 21, invoice, null).amountNote
            val sats = formatMsatsAsSats(Bolt11.decode(invoice)!!.amountMsats!!)
            assertEquals(name, "You entered 21 sats, but the invoice is for $sats sats.", note)
        }
        for ((name, invoice) in MadeUpInvoice.unreadable) {
            assertRefused(name, runCatching { offerConfirmPage(variable, 21, invoice, null) })
        }
        // Where the member chooses the amount, the invoice still has to match it.
        for ((name, invoice) in MadeUpInvoice.refused) {
            assertRefused(name, runCatching { offerConfirmPage(offer(NofferPricing.SPONTANEOUS), 21, invoice, null) })
        }
        assertNull(offerConfirmPage(offer(NofferPricing.FIXED), null, exact, null).amountNote)
    }

    @Test fun `the member sees the invoice's own amount`() {
        // The confirm page shows whole sats, and never less than will be paid.
        val offer = offer(NofferPricing.FIXED)
        assertEquals(2_100_000L, offerConfirmPage(offer, null, MadeUpInvoice.make("21m"), null).amountSats)
        assertEquals(22L, offerConfirmPage(offer, null, MadeUpInvoice.make("210010p"), null).amountSats)
        val separator = java.text.DecimalFormatSymbols.getInstance().decimalSeparator
        assertEquals("21", formatMsatsAsSats(21_000))
        assertEquals("21${separator}001", formatMsatsAsSats(21_001))
        assertEquals("21${separator}5", formatMsatsAsSats(21_500))
    }
}
