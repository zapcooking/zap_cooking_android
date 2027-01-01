package cooking.zap.app.viewmodel

import cooking.zap.app.viewmodel.FeedChoiceStore.Choice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import cooking.zap.app.FeatureFlags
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
    private fun lands(pubkey: String) = landing(pubkey).type
    private fun landing(pubkey: String?, fresh: Boolean = true) =
        store().landing(pubkey, freshEnabled = fresh, onlyFoodEnabled = false, trendingEnabled = false, forYouEnabled = false)

    /** The two feeds that left the app. */
    private val gone = listOf(FeedType.ONLY_FOOD, FeedType.TRENDING)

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
    fun `an update without a saved choice had OnlyFood, so it opens Fresh and is told`() {
        store().migrate(listOf(a), a)
        assertEquals(FeedType.FRESH, lands(a))
        assertFalse(store().hasFreshDefaultMarker(a))
        assertEquals(FeedType.ONLY_FOOD, store().movedFrom(a))
        assertEquals(FeedType.FRESH, lands(a))
    }

    @Test
    fun `an update keeps every saved choice but the feeds that are gone`() {
        for (type in FeedType.entries) {
            val prefs = FakeSharedPreferences()
            prefs.values["last_feed_type"] = type.name
            FeedChoiceStore(prefs).migrate(listOf(a), a)
            val landed = FeedChoiceStore(prefs).landing(a, freshEnabled = true, onlyFoodEnabled = false, trendingEnabled = false, forYouEnabled = false).type
            assertEquals(if (type in gone) FeedType.FRESH else if (type == FeedType.FOR_YOU) FeedType.FOLLOWS else type, landed)
            assertEquals(type.takeIf { it in gone }, FeedChoiceStore(prefs).movedFrom(a))
            assertEquals("the saved name is left alone", type.name, prefs.values["last_feed_type_$a"])
            assertFalse("the device-wide choice is moved, not copied", prefs.contains("last_feed_type"))
        }
    }

    // OnlyFood and Trending left the app

    @Test
    fun `a saved OnlyFood or Trending opens Fresh, or Follows with Fresh off, for every account`() {
        for (type in gone) {
            val prefs = FakeSharedPreferences()
            val store = FeedChoiceStore(prefs)
            store.migrate(emptyList(), null)
            store.save(a, Choice(type))
            store.save(b, Choice(type))
            for (account in listOf(a, b)) {
                assertEquals(FeedType.FOLLOWS, store.landing(account, freshEnabled = false, onlyFoodEnabled = false, trendingEnabled = false, forYouEnabled = false).type)
                assertEquals(FeedType.FRESH, store.landing(account, freshEnabled = true, onlyFoodEnabled = false, trendingEnabled = false, forYouEnabled = false).type)
                assertEquals(type, store.movedFrom(account))
            }
            store.movedLineShown(a)
            assertEquals(FeedType.FRESH, store.landing(a, freshEnabled = true, onlyFoodEnabled = false, trendingEnabled = false, forYouEnabled = false).type)
            assertNull("once per account", store.movedFrom(a))
            assertEquals("the other account still gets its own", type, store.movedFrom(b))
        }
    }

    @Test
    fun `a saved For You opens Follows with no line, whether Fresh is on or off`() {
        store().migrate(emptyList(), null)
        store().save(a, Choice(FeedType.FOR_YOU))
        assertEquals(Choice(FeedType.FOLLOWS), landing(a))
        assertEquals(Choice(FeedType.FOLLOWS), landing(a, fresh = false))
        assertNull(store().movedFrom(a))
        assertEquals("switched on again", FeedType.FOR_YOU, store().landing(a, forYouEnabled = true).type)
    }

    @Test
    fun `the line waits while another feed is picked`() {
        store().migrate(emptyList(), null)
        store().save(a, Choice(FeedType.TRENDING))
        lands(a)
        store().save(a, Choice(FeedType.FOLLOWS))
        assertEquals(FeedType.FOLLOWS, lands(a))
        assertEquals(FeedType.TRENDING, store().movedFrom(a))
    }

    @Test
    fun `a new account, nobody signed in, and a relay that is gone get no line`() {
        store().migrate(emptyList(), null)
        assertEquals(FeedType.FRESH, lands(a))
        assertNull(store().movedFrom(a))
        store().save(b, Choice(FeedType.RELAY))
        assertEquals(FeedType.RELAY, lands(b))
        assertNull(store().movedFrom(b))
        landing(null)
        assertTrue(prefs.values.keys.none { it.startsWith("moved_to_fresh_line") })
    }

    @Test
    fun `switched on again, a saved OnlyFood or Trending is back`() {
        store().migrate(emptyList(), null)
        store().save(a, Choice(FeedType.ONLY_FOOD))
        store().save(b, Choice(FeedType.TRENDING))
        lands(a); lands(b)
        assertEquals(FeedType.ONLY_FOOD, store().landing(a, onlyFoodEnabled = true).type)
        assertEquals(FeedType.TRENDING, store().landing(b, trendingEnabled = true).type)
    }

    @Test
    fun `all three feeds are switched off in this build, and can't be picked`() {
        assertFalse(FeatureFlags.ONLY_FOOD_ENABLED)
        assertFalse(FeatureFlags.TRENDING_FEED_ENABLED)
        assertFalse(FeatureFlags.FOR_YOU_FEED_ENABLED)
        assertEquals(gone.toSet() + FeedType.FOR_YOU, FeedType.entries.filterNot { FreshFeedSwitch.selectable(it) }.toSet())
        assertEquals(FeedType.FRESH, FeedChoiceStore.fallback())
    }

    @Test
    fun `a relay, relay set or list that is gone opens Fresh, or Follows with Fresh off`() {
        fun opens(choice: Choice, fresh: Boolean = true) =
            FeedChoiceStore.opens(choice, fresh) { pubkey, dTag -> pubkey == b && dTag == "cooks" }
        val missing = listOf(
            Choice(FeedType.RELAY), Choice(FeedType.RELAY, relaySetName = "Cooks"),
            Choice(FeedType.LIST), Choice(FeedType.LIST, listPubkey = b, listDTag = "deleted"),
        )
        for (choice in missing) {
            assertEquals("$choice", FeedType.FRESH, opens(choice))
            assertEquals("$choice", FeedType.FOLLOWS, opens(choice, fresh = false))
        }
        for (choice in listOf(
            Choice(FeedType.RELAY, relayUrl = "wss://a"), Choice(FeedType.RELAY, relaySetName = "Cooks", relaySetRelays = setOf("wss://a")),
            Choice(FeedType.LIST, listPubkey = b, listDTag = "cooks"), Choice(FeedType.FOLLOWS), Choice(FeedType.FRESH),
        )) assertEquals("$choice", choice.type, opens(choice))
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
    fun `on an update the saved choice is the active account's, and the others had OnlyFood`() {
        oldChoice("last_feed_type" to "EXTENDED_FOLLOWS")
        store().migrate(listOf(a, b), b)
        assertEquals(FeedType.EXTENDED_FOLLOWS, lands(b))
        assertNull(store().movedFrom(b))
        assertEquals(FeedType.FRESH, lands(a))
        assertEquals(FeedType.ONLY_FOOD, store().movedFrom(a))
    }

    @Test
    fun `an active account missing from the account list is still an existing one`() {
        store().migrate(emptyList(), a)
        assertEquals(FeedType.FRESH, lands(a))
        assertEquals(FeedType.ONLY_FOOD, store().movedFrom(a))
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
        assertNull("b never had OnlyFood", store().movedFrom(b))
    }

    @Test
    fun `until the one-time write has run nobody gets the marker`() {
        assertEquals(FeedType.FRESH, lands(a))
        assertFalse(store().hasFreshDefaultMarker(a))
    }

    // Picking a feed

    @Test
    fun `a feed picked by an account that landed on Fresh survives a restart`() {
        store().migrate(emptyList(), null)
        assertEquals(FeedType.FRESH, lands(a))
        store().save(a, Choice(FeedType.FOLLOWS))
        assertEquals(FeedType.FOLLOWS, lands(a))
        assertEquals(FeedType.FOLLOWS, lands(a))
    }

    @Test
    fun `each account keeps its own pick across switches`() {
        store().migrate(emptyList(), null)
        store().save(a, Choice(FeedType.FOLLOWS))
        assertEquals(FeedType.FRESH, lands(b))
        store().save(b, Choice(FeedType.RELAY, relayUrl = "wss://nos.lol"))
        assertEquals(FeedType.FOLLOWS, lands(a))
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
    fun `an unknown saved name opens Fresh, and is left alone`() {
        store().migrate(emptyList(), null)
        prefs.values["last_feed_type_$a"] = "GONE"
        assertEquals(FeedType.FRESH, lands(a))
        assertEquals("GONE", prefs.values["last_feed_type_$a"])
    }

    @Test
    fun `with the flag off nobody lands on Fresh, and the pick comes back with the flag`() {
        store().migrate(emptyList(), null)
        assertEquals(FeedType.FOLLOWS, landing(a, fresh = false).type)
        assertFalse(store().hasFreshDefaultMarker(a))
        store().save(a, Choice(FeedType.FRESH))
        assertEquals(FeedType.FOLLOWS, landing(a, fresh = false).type)
        assertEquals(FeedType.FRESH, lands(a))
    }

    @Test
    fun `nobody signed in lands on Fresh, or Follows with Fresh off, and writes nothing`() {
        store().migrate(emptyList(), null)
        val edits = prefs.edits
        assertEquals(FeedType.FRESH, landing(null).type)
        assertEquals(FeedType.FOLLOWS, landing(null, fresh = false).type)
        assertEquals(edits, prefs.edits)
    }

    @Test
    fun `a removed account added again is a new sign-in, and the other account is untouched`() {
        oldChoice("last_feed_type" to "RELAY", "last_relay_url" to "wss://nos.lol")
        store().migrate(listOf(a, b), a)
        store().save(a, Choice(FeedType.TRENDING))
        lands(a); lands(b)
        store().forget(a)
        assertTrue(prefs.values.keys.none { it.endsWith(a) })
        assertEquals(FeedType.FRESH, lands(a))
        assertNull(store().movedFrom(a))
        assertEquals(FeedType.ONLY_FOOD, store().movedFrom(b))
    }
}
