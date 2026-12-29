package cooking.zap.app.relay

import android.app.Application
import android.content.SharedPreferences
import cooking.zap.app.viewmodel.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** When a relay is set aside after server errors. Made-up times; no connections. */
class RelayHealthTrackerTest {
    private val files = HashMap<String, SharedPreferences>()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
    }
    private var now = 1_800_000_000_000L
    private val relay = "wss://relay.example.com"
    private val second = 1000L
    private val minute = 60 * second

    private fun tracker() = RelayHealthTracker(app, "me") { now }

    /** Server errors [every] so often for [long], like [Relay] trying again and again. */
    private fun RelayHealthTracker.errors(url: String, long: Long, every: Long = 3 * second) {
        val end = now + long
        while (now < end) {
            onServerError(url, 502)
            now += every
        }
    }

    @Test fun `one server error doesn't set a relay aside`() {
        val health = tracker()
        health.onServerError(relay, 502)
        assertFalse(health.isBad(relay))
        assertEquals(emptySet<String>(), health.getBadRelays())
        assertFalse(tracker().isBad(relay))
    }

    @Test fun `a short restart doesn't either, however often the app tries`() {
        val health = tracker()
        health.errors(relay, 50 * second)
        assertFalse(health.isBad(relay))
    }

    @Test fun `a restart of ten seconds doesn't, with the app trying every three seconds`() {
        val health = tracker()
        health.errors(relay, 10 * second, every = 3 * second)
        assertFalse(health.isBad(relay))
        assertEquals(emptySet<String>(), health.getBadRelays())
    }

    @Test fun `a mark that ran out is told once, until the next one`() {
        val health = tracker()
        assertFalse(health.hasEndedMark())
        repeat(2) {
            health.errors(relay, 3 * minute, every = minute)
            assertTrue(health.isBad(relay))
            assertFalse(health.hasEndedMark())
            now += 61 * minute
            // Whoever notices first that it ran out.
            if (it == 0) assertFalse(health.isBad(relay)) else assertEquals(emptySet<String>(), health.getBadRelays())
            assertTrue(health.hasEndedMark())
            assertTrue(health.takeEndedMark())
            assertFalse(health.hasEndedMark())
        }
        // Not carried over to another account.
        health.errors(relay, 3 * minute, every = minute)
        now += 61 * minute
        assertTrue(health.hasEndedMark())
        health.reload("another")
        assertFalse(health.hasEndedMark())
    }

    @Test fun `a rebuild brings the relay back and keeps the other connections`() = FakeRelays().use { relays ->
        val health = tracker()
        relays.pool.healthTracker = health
        val another = "wss://another.example.com"
        val configs = listOf(relay, another).map { RelayConfig(it, read = true, write = true) }
        health.errors(relay, 3 * minute, every = minute)
        relays.pool.updateRelays(configs)
        assertEquals(listOf(another), relays.pool.getRelayUrls())
        val kept = connections(relays.pool).single()

        now += 61 * minute
        relays.pool.updateRelays(configs)
        assertEquals(setOf(relay, another), relays.pool.getRelayUrls().toSet())
        assertSame(kept, connections(relays.pool).first { it.config.url == another })
    }

    private fun connections(pool: RelayPool): List<Relay> {
        val field = RelayPool::class.java.getDeclaredField("relays").apply { isAccessible = true }
        return (field.get(pool) as List<*>).map { it as Relay }
    }

    @Test fun `three server errors in ten minutes do, for an hour`() {
        val health = tracker()
        var changes = 0
        health.onBadRelaysChanged = { changes++ }
        repeat(2) { health.onServerError(relay, 502); now += 4 * minute }
        assertFalse(health.isBad(relay))
        health.onServerError(relay, 503)
        assertTrue(health.isBad(relay))
        assertEquals(setOf(relay), health.getBadRelays())
        assertEquals(1, changes)

        now += 59 * minute
        assertTrue(health.isBad(relay))
        assertTrue(tracker().isBad(relay))
        now += 2 * minute
        assertFalse(tracker().isBad(relay))
        assertFalse(health.isBad(relay))
        assertEquals(emptySet<String>(), health.getBadRelays())
    }

    @Test fun `errors further apart don't add up`() {
        val health = tracker()
        health.errors(relay, 60 * minute, every = 6 * minute)
        assertFalse(health.isBad(relay))
    }

    @Test fun `each relay is counted on its own`() {
        val health = tracker()
        repeat(2) { health.onServerError(relay, 502); now += minute }
        health.onServerError("wss://another.example.com", 502)
        assertEquals(emptySet<String>(), health.getBadRelays())
    }

    @Test fun `clearing a mark starts the count again`() {
        val health = tracker()
        health.errors(relay, 5 * minute, every = minute)
        assertTrue(health.isBad(relay))
        health.clearBadRelay(relay)
        repeat(2) { health.onServerError(relay, 502); now += minute }
        assertFalse(health.isBad(relay))
        health.clearBadRelay(relay)
        health.onServerError(relay, 502)
        assertFalse(health.isBad(relay))
    }

    @Test fun `the Pantry and the inbox are never set aside`() {
        val health = tracker()
        for (url in ours) {
            health.errors(url, 20 * minute, every = minute)
            assertFalse(url, health.isBad(url))
        }
        assertEquals(emptySet<String>(), health.getBadRelays())
    }

    @Test fun `a mark an earlier version saved for them is ignored`() {
        val saved = (ours + relay).joinToString("\n") { "$it\t${now - minute}" }
        app.getSharedPreferences("wisp_relay_health_me", 0).edit().putString("bad_relays_v2", saved).apply()
        val health = tracker()
        assertEquals(setOf(relay), health.getBadRelays())
        for (url in ours) assertFalse(url, health.isBad(url))
        // Also after switching to an account that has them.
        val switched = RelayHealthTracker(app, "another") { now }
        switched.reload("me")
        assertEquals(setOf(relay), switched.getBadRelays())
    }

    @Test fun `only our own addresses count as ours`() {
        for (url in ours) assertTrue(url, RelayConfig.isOwn(url))
        for (url in listOf(
            relay, "wss://pantry.zap.cooking.example.com", "wss://example.com/pantry.zap.cooking",
            "wss://notpantry.zap.cooking", "wss://zap.cooking", ""
        )) assertFalse(url, RelayConfig.isOwn(url))
    }

    private val ours = listOf(
        "wss://pantry.zap.cooking", "wss://inbox.zap.cooking",
        "wss://pantry.zap.cooking/", "wss://Inbox.Zap.Cooking", "wss://pantry.zap.cooking/path"
    )

    @Test fun `the marks can be read while errors are recorded`() {
        // Every look at the clock is 31 seconds later, so marks start and run out all the time.
        val clock = AtomicLong(now)
        val health = RelayHealthTracker(app, "me") { clock.addAndGet(31 * second) }
        val done = AtomicBoolean(false)
        val threads = Executors.newFixedThreadPool(2)
        try {
            val reading = threads.submit {
                while (!done.get()) {
                    health.getBadRelays()
                    health.isBad("wss://relay1.example.com")
                    health.takeEndedMark()
                }
            }
            val recording = threads.submit {
                try {
                    repeat(20_000) { health.onServerError("wss://relay${it / 3 % 40}.example.com", 502) }
                } finally {
                    done.set(true)
                }
            }
            recording.get(20, TimeUnit.SECONDS)
            reading.get(20, TimeUnit.SECONDS)
        } finally {
            done.set(true)
            threads.shutdownNow()
        }
    }
}
