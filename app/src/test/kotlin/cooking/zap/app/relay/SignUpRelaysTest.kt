package cooking.zap.app.relay

import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.ProbeResult.Answer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * A new account writes to two relays Fresh reads, run by different operators, and sign-up never
 * waits for a relay longer than its limit. No test here uses the network.
 */
class SignUpRelaysTest {
    @get:Rule val limit: Timeout = Timeout.seconds(60)

    private val nos = "wss://nos.lol"
    private val snort = "wss://relay.snort.social"
    private val primal = "wss://relay.primal.net"
    private val damus = "wss://relay.damus.io"
    private val mom = "wss://nostr.mom"
    private val net = "wss://relay.nostr.net"

    private fun ok(url: String, ms: Long = 100) = ProbeResult(url, Answer.ACCEPTED, ms)
    private fun refused(url: String) = ProbeResult(url, Answer.REFUSED, 1)
    private fun silent(url: String) = ProbeResult(url, Answer.SILENT)
    private fun other(range: IntRange) = range.map { "wss://o$it.example" }

    /** Ten others that all answer faster than the relays Fresh reads. */
    private val others = other(1..10).mapIndexed { i, url -> ok(url, i + 1L) }

    // ---- the choice ---------------------------------------------------------------

    @Test fun `all three answer - they come first, the fastest first`() = assertEquals(
        listOf(snort, nos, primal) + other(1..5),
        SignUpRelays.choose(others + listOf(ok(nos, 300), ok(snort, 200), ok(primal, 400))),
    )

    @Test fun `one answers - a silent one goes last`() {
        assertEquals(
            listOf(snort) + other(1..6) + nos,
            SignUpRelays.choose(others + listOf(silent(nos), ok(snort), silent(primal))),
        )
        assertEquals(
            listOf(nos) + other(1..6) + snort,
            SignUpRelays.choose(others + listOf(ok(nos), silent(snort), silent(primal))),
        )
    }

    @Test fun `none answers - nos and Snort go last`() {
        val fresh = listOf(silent(primal), silent(snort), silent(nos))
        assertEquals(other(1..6) + nos + snort, SignUpRelays.choose(others + fresh))
        assertEquals(listOf(nos, snort), SignUpRelays.choose(fresh))
        assertEquals(listOf(nos, snort), SignUpRelays.choose(emptyList()))
    }

    @Test fun `one that refused is only used when nothing else is left`() {
        assertEquals(listOf(snort, primal), SignUpRelays.choose(listOf(refused(nos), silent(snort), silent(primal))))
        assertEquals(listOf(snort, primal), SignUpRelays.choose(listOf(refused(nos), ok(snort), silent(primal))))
        assertEquals(listOf(snort, primal), SignUpRelays.choose(listOf(refused(nos), ok(snort), ok(primal))))
        assertEquals(listOf(primal, nos), SignUpRelays.choose(listOf(refused(nos), refused(snort), silent(primal))))
        assertEquals(listOf(nos, snort), SignUpRelays.choose(listOf(refused(nos), refused(snort), refused(primal))))
    }

    @Test fun `nos and mom count as one operator`() = assertEquals(
        listOf(mom, nos, snort),
        SignUpRelays.choose(listOf(ok(mom, 1), ok(nos, 2), silent(snort), silent(primal))),
    )

    @Test fun `Damus from the lists counts, but is never added`() {
        assertEquals(listOf(damus, snort), SignUpRelays.choose(listOf(ok(damus), ok(snort, 200), silent(nos), silent(primal))))
        assertFalse(damus in SignUpRelays.choose(listOf(silent(damus))))
    }

    @Test fun `another relay that didn't take the test is never used`() = assertEquals(
        listOf(nos, snort),
        SignUpRelays.choose(listOf(silent("wss://a.example"), refused("wss://b.example"), silent(nos))),
    )

    // ---- the search ---------------------------------------------------------------

    /** Relay lists that name the relays Fresh reads most, so the search for candidates skips them. */
    private val lists = (0 until 20).map { i ->
        val urls = listOf(primal, nos, damus, snort, "wss://top.example") + (1..10).filter { i < 14 - it }.map { "wss://o$it.example" }
        NostrEvent.createUnsigned("1".repeat(64), 10002, "", urls.map { listOf("r", it) }, 1_700_000_000L + i)
    }

    @Test fun `the most listed relays are skipped, yet the account gets the ones Fresh reads`() = runBlocking {
        val phases = CopyOnWriteArrayList<OnboardingPhase>()
        val probing = CopyOnWriteArrayList<String>()
        val found = RelayProber.select({ lists }, { ok(it, 5) }, phases::add, probing::add)
        assertEquals("the candidates", other(1..10).toSet(), probing.toSet())
        assertEquals(setOf(nos, snort, primal), found.take(3).map { it.url }.toSet())
        assertEquals(SignUpRelays.COUNT, found.size)
        assertTrue(found.all { it.read && it.write })
        assertEquals(OnboardingPhase.DONE, phases.last())
    }

    @Test fun `without relay lists the defaults are tested, and only passers are used`() = runBlocking {
        val phases = CopyOnWriteArrayList<OnboardingPhase>()
        val passes = RelayProber.select({ emptyList() }, ::ok, phases::add)
        assertEquals(setOf(nos, snort, primal, net), passes.map { it.url }.toSet())
        assertEquals(OnboardingPhase.FAILED, phases.last())
        val fails = RelayProber.select({ error("no connection") }, { error("no connection") })
        assertEquals(listOf(nos, snort), fails.map { it.url })
    }

    @Test fun `a test that never ends, even when cancelled, doesn't hold up sign-up`() = runBlocking {
        val stuck = CountDownLatch(1)
        try {
            val some = RelayProber.select({ lists }, { if (it == nos) stuck.await(); ok(it, 5) }, limitMs = 1_000)
            assertEquals(SignUpRelays.COUNT, some.size)
            assertEquals(setOf(snort, primal), some.take(2).map { it.url }.toSet())
            assertFalse(nos in some.map { it.url })
            val none = RelayProber.select({ emptyList() }, { CompletableDeferred<ProbeResult>().await() }, limitMs = 300)
            assertEquals(listOf(nos, snort), none.map { it.url })
        } finally {
            stuck.countDown()
        }
    }
}
