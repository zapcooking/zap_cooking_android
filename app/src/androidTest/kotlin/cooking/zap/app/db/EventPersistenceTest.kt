package cooking.zap.app.db

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cooking.zap.app.nostr.NostrEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Writes to the app's real event database, and removes what it adds.
 *
 * **Emulator only, never a phone with a real account.** Gradle's `connectedAndroidTest` runs
 * on every connected device and normally uninstalls the app afterwards, which deletes the keys
 * stored there. `adb -s` doesn't limit Gradle. Before running it:
 * 1. Check that `adb devices` lists only the emulator. If a phone is listed, stop.
 * 2. Set `ANDROID_SERIAL=emulator-5554` as well.
 */
@RunWith(AndroidJUnit4::class)
class EventPersistenceTest {
    private val added = ArrayList<String>()
    private lateinit var persistence: EventPersistence

    @Before
    fun setUp() {
        WispObjectBox.init(InstrumentationRegistry.getInstrumentation().targetContext)
        persistence = EventPersistence(null)
    }

    @After
    fun tearDown() {
        val box = WispObjectBox.store.boxFor(EventEntity::class.java)
        box.query(EventEntity_.eventId.oneOf(added.toTypedArray())).build().use { it.remove() }
    }

    private fun event() = NostrEvent(
        id = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").also { added += it },
        pubkey = "1".repeat(64), created_at = 1_000_000, kind = 30023,
        tags = listOf(listOf("d", "test")), content = "", sig = "0".repeat(128),
    )

    private fun stored(event: NostrEvent): Boolean {
        repeat(50) { if (persistence.hasEvent(event.id)) return true else Thread.sleep(100) }
        return false
    }

    @Test
    fun oneEventAlreadyStored_theRestOfItsBatchIsSaved() {
        val old = event()
        persistence.persistEvent(old)
        assertTrue(stored(old))

        // Sent together, so they are written in one batch.
        val new = List(3) { event() }
        (listOf(old) + new).forEach(persistence::persistEvent)

        assertEquals(new, new.filter(::stored))
    }

    @Test
    fun sameEventTwiceInABatch_theBatchIsSaved() {
        val twice = event()
        val other = event()
        listOf(twice, twice, other).forEach(persistence::persistEvent)
        assertTrue(stored(twice))
        assertTrue(stored(other))
    }
}
