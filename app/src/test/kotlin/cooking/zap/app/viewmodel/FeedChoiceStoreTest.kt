package cooking.zap.app.viewmodel

import cooking.zap.app.viewmodel.FeedChoiceStore.Choice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Where an account lands (port of iOS `FeedKindStoreTests`). A new
 * [FeedChoiceStore] on the same preferences is an app restart.
 */
class FeedChoiceStoreTest {

    private val a = "aa".repeat(32)
    private val b = "bb".repeat(32)
    private val prefs = FakeSharedPreferences()
    private fun store() = FeedChoiceStore(prefs)
    private fun lands(pubkey: String) = store().landing(pubkey, freshEnabled = true).type

    /** The app before this change: one choice for the whole device. */
    private fun oldChoice(vararg values: Pair<String, String>) { prefs.values.putAll(values) }

    // A new sign-in

    @Test
    fun `a new sign-in lands on Fresh every time, and no choice is saved`() {
        store().migrate(emptyList(), null) // fresh install: nobody is signed in
        assertEquals(FeedType.FRESH, lands(a))
        assertFalse(prefs.contains("last_feed_type_$a"))
        assertTrue(store().hasFreshDefaultMarker(a))
        assertEquals(FeedType.FRESH, lands(a))
        assertFalse(prefs.contains("last_feed_type_$a"))
    }

    @Test
    fun `a new account on a phone with a saved choice lands on Fresh, and the first account keeps its choice`() {
        oldChoice("last_feed_type" to "FOLLOWS")
        store().migrate(listOf(a), a)
        assertEquals(FeedType.FRESH, lands(b))
        assertEquals(FeedType.FOLLOWS, lands(a))
    }

    // An update, with accounts already signed in

    @Test
    fun `an update without a saved choice keeps OnlyFood`() {
        store().migrate(listOf(a), a)
        assertEquals(FeedType.ONLY_FOOD, lands(a))
        assertFalse(store().hasFreshDefaultMarker(a))
        assertEquals(FeedType.ONLY_FOOD, lands(a))
    }

    @Test
    fun `an update keeps every saved choice`() {
        for (type in FeedType.entries) {
            val prefs = FakeSharedPreferences()
            prefs.values["last_feed_type"] = type.name
            FeedChoiceStore(prefs).migrate(listOf(a), a)
            assertEquals(type, FeedChoiceStore(prefs).landing(a, freshEnabled = true).type)
            assertFalse("the device-wide choice is moved, not copied", prefs.contains("last_feed_type"))
        }
    }

    @Test
    fun `an update keeps the relay, relay set or list the choice names`() {
        oldChoice("last_feed_type" to "RELAY", "last_relay_url" to "wss://nos.lol")
        store().migrate(listOf(a), a)
        assertEquals(Choice(FeedType.RELAY, relayUrl = "wss://nos.lol"), store().landing(a, freshEnabled = true))

        val set = FakeSharedPreferences()
        set.values.putAll(mapOf("last_feed_type" to "RELAY", "last_relay_set_name" to "Cooks", "last_relay_set_relays" to "wss://a,wss://b"))
        FeedChoiceStore(set).migrate(listOf(a), a)
        assertEquals(
            Choice(FeedType.RELAY, relaySetName = "Cooks", relaySetRelays = setOf("wss://a", "wss://b")),
            FeedChoiceStore(set).landing(a, freshEnabled = true),
        )

        val list = FakeSharedPreferences()
        list.values.putAll(mapOf("last_feed_type" to "LIST", "last_list_pubkey" to b, "last_list_dtag" to "cooks"))
        FeedChoiceStore(list).migrate(listOf(a), a)
        assertEquals(Choice(FeedType.LIST, listPubkey = b, listDTag = "cooks"), FeedChoiceStore(list).landing(a, freshEnabled = true))
    }

    @Test
    fun `on an update the saved choice is the active account's, and the others keep OnlyFood`() {
        oldChoice("last_feed_type" to "TRENDING")
        store().migrate(listOf(a, b), b)
        assertEquals(FeedType.TRENDING, lands(b))
        assertEquals(FeedType.ONLY_FOOD, lands(a))
    }

    @Test
    fun `an active account missing from the account list is still an existing one`() {
        store().migrate(emptyList(), a)
        assertEquals(FeedType.ONLY_FOOD, lands(a))
    }

    @Test
    fun `the one-time write runs once, and a rerun cannot move a new user`() {
        store().migrate(listOf(a), a)
        assertEquals(FeedType.FRESH, lands(b))
        val edits = prefs.edits
        store().migrate(listOf(a, b), b)
        assertEquals("already done: nothing written", edits, prefs.edits)

        // Even with the device flag lost, the marker keeps the new user on Fresh.
        prefs.values.remove("fresh_default_migration_v1_done")
        store().migrate(listOf(a, b), b)
        assertEquals(FeedType.FRESH, lands(b))
        assertFalse(prefs.contains("last_feed_type_$b"))
        assertEquals(FeedType.ONLY_FOOD, lands(a))
    }

    @Test
    fun `until the one-time write has run nobody gets Fresh or the marker`() {
        assertEquals(FeedType.ONLY_FOOD, lands(a))
        assertFalse(store().hasFreshDefaultMarker(a))
    }

    // Picking a feed

    @Test
    fun `OnlyFood picked by an account that landed on Fresh survives a restart`() {
        store().migrate(emptyList(), null)
        assertEquals(FeedType.FRESH, lands(a))
        store().save(a, Choice(FeedType.ONLY_FOOD))
        assertEquals(FeedType.ONLY_FOOD, lands(a))
        assertEquals(FeedType.ONLY_FOOD, lands(a))
    }

    @Test
    fun `each account keeps its own pick across switches`() {
        store().migrate(emptyList(), null)
        store().save(a, Choice(FeedType.ONLY_FOOD))
        assertEquals(FeedType.FRESH, lands(b))
        store().save(b, Choice(FeedType.RELAY, relayUrl = "wss://nos.lol"))
        assertEquals(FeedType.ONLY_FOOD, lands(a))
        assertEquals(Choice(FeedType.RELAY, relayUrl = "wss://nos.lol"), store().landing(b, freshEnabled = true))
        store().save(a, Choice(FeedType.FRESH))
        assertEquals(FeedType.FRESH, lands(a))
        assertEquals(FeedType.RELAY, lands(b))
    }

    @Test
    fun `a relay and a relay set replace each other`() {
        store().migrate(emptyList(), null)
        store().save(a, Choice(FeedType.RELAY, relayUrl = "wss://nos.lol"))
        store().save(a, Choice(FeedType.RELAY, relaySetName = "Cooks", relaySetRelays = setOf("wss://a")))
        store().landing(a, freshEnabled = true).let {
            assertNull(it.relayUrl)
            assertEquals(setOf("wss://a"), it.relaySetRelays)
        }
        store().save(a, Choice(FeedType.RELAY, relayUrl = "wss://nos.lol"))
        assertEquals(Choice(FeedType.RELAY, relayUrl = "wss://nos.lol"), store().landing(a, freshEnabled = true))
    }

    // Choices that can't be honoured, the flag, sign-out

    @Test
    fun `an unknown saved name falls back to OnlyFood, not Fresh, and is left alone`() {
        store().migrate(emptyList(), null)
        prefs.values["last_feed_type_$a"] = "GONE"
        assertEquals(FeedType.ONLY_FOOD, lands(a))
        assertEquals("GONE", prefs.values["last_feed_type_$a"])
    }

    @Test
    fun `with the flag off nobody lands on Fresh, and the pick comes back with the flag`() {
        store().migrate(emptyList(), null)
        assertEquals(FeedType.ONLY_FOOD, store().landing(a, freshEnabled = false).type)
        assertFalse(store().hasFreshDefaultMarker(a))
        store().save(a, Choice(FeedType.FRESH))
        assertEquals(FeedType.ONLY_FOOD, store().landing(a, freshEnabled = false).type)
        assertEquals(FeedType.FRESH, lands(a))
    }

    @Test
    fun `nobody signed in lands on OnlyFood and writes nothing`() {
        store().migrate(emptyList(), null)
        val edits = prefs.edits
        assertEquals(FeedType.ONLY_FOOD, store().landing(null, freshEnabled = true).type)
        assertEquals(edits, prefs.edits)
    }

    @Test
    fun `a removed account added again is a new sign-in, and the other account is untouched`() {
        oldChoice("last_feed_type" to "RELAY", "last_relay_url" to "wss://nos.lol")
        store().migrate(listOf(a, b), a)
        store().forget(a)
        assertTrue(prefs.values.keys.none { it.endsWith(a) })
        assertEquals(FeedType.FRESH, lands(a))
        assertEquals(FeedType.ONLY_FOOD, lands(b))
    }
}
