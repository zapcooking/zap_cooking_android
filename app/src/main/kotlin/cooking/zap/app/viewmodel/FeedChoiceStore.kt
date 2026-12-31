package cooking.zap.app.viewmodel

import android.content.SharedPreferences
import cooking.zap.app.FeatureFlags

/**
 * The feed an account picked, and the feed it lands on. Port of iOS
 * `FeedKindStore` and `FeedDefaultMigration`.
 *
 * - The choice is kept per account (`last_feed_type_<pubkey>` and friends).
 *   It used to be one per device, and was erased on every account switch.
 * - Only an explicit pick is saved ([save]). Landing on the default writes no
 *   choice, so "never picked one" stays distinct from "picked OnlyFood".
 * - An account that never picked lands on [fallback]: Fresh, or Follows while
 *   Fresh is off. So does a saved choice that can't be honoured (an unknown
 *   name, a relay or list that is gone, a feed that is switched off) and a
 *   phone where nobody is signed in.
 * - OnlyFood and Trending are switched off. An account that has one of them
 *   saved, picked or given by [migrate], lands on [fallback] and is owed one
 *   line that says so ([movedFrom]). The saved name is left alone, so the
 *   choice is still there if the feed is switched on again.
 * - For You is switched off too. Saved, it opens Follows, with no line.
 *
 * The marker (`fresh_default_applied_<pubkey>`) records that an account got
 * Fresh as its default. If the device flag is ever lost and [migrate] runs
 * again, marked accounts are skipped, so a new user is never told that a feed
 * they never had has moved.
 */
class FeedChoiceStore(private val prefs: SharedPreferences) {

    /** One account's saved choice, with the target a relay or list feed needs. */
    data class Choice(
        val type: FeedType,
        val relayUrl: String? = null,
        val relaySetName: String? = null,
        val relaySetRelays: Set<String> = emptySet(),
        val listPubkey: String? = null,
        val listDTag: String? = null,
    )

    /** Record an explicit pick. A relay or list target left null keeps the one saved before. */
    fun save(pubkey: String, choice: Choice) {
        val editor = prefs.edit().putString(key(KEY_TYPE, pubkey), choice.type.name)
        when {
            choice.type == FeedType.RELAY && choice.relaySetName != null -> {
                editor.putString(key(KEY_RELAY_SET_NAME, pubkey), choice.relaySetName)
                editor.putString(key(KEY_RELAY_SET_RELAYS, pubkey), choice.relaySetRelays.joinToString(","))
                editor.remove(key(KEY_RELAY_URL, pubkey))
            }
            choice.type == FeedType.RELAY -> {
                if (choice.relayUrl != null) editor.putString(key(KEY_RELAY_URL, pubkey), choice.relayUrl)
                editor.remove(key(KEY_RELAY_SET_NAME, pubkey)).remove(key(KEY_RELAY_SET_RELAYS, pubkey))
            }
            choice.type == FeedType.LIST && choice.listPubkey != null && choice.listDTag != null -> {
                editor.putString(key(KEY_LIST_PUBKEY, pubkey), choice.listPubkey)
                editor.putString(key(KEY_LIST_DTAG, pubkey), choice.listDTag)
            }
        }
        editor.apply()
    }

    /**
     * Where [pubkey] lands at startup. Writes no choice; the Fresh default
     * writes the marker, and a saved feed that is gone is noted for the line.
     * Null: nobody is signed in.
     */
    fun landing(
        pubkey: String?,
        freshEnabled: Boolean = FeatureFlags.FRESH_FEED_ENABLED,
        onlyFoodEnabled: Boolean = FeatureFlags.ONLY_FOOD_ENABLED,
        trendingEnabled: Boolean = FeatureFlags.TRENDING_FEED_ENABLED,
        forYouEnabled: Boolean = FeatureFlags.FOR_YOU_FEED_ENABLED,
    ): Choice {
        val fallback = Choice(fallback(freshEnabled))
        if (pubkey == null) return fallback
        val savedName = prefs.getString(key(KEY_TYPE, pubkey), null)
        if (savedName == null) {
            // Never picked. Marked only once the one-time write has run, so
            // this account is known to be new.
            if (freshEnabled && isMigrated) prefs.edit().putBoolean(key(KEY_FRESH_DEFAULT, pubkey), true).apply()
            return fallback
        }
        val type = FeedType.entries.firstOrNull { it.name == savedName }
        if (type == null) return fallback
        if (!FreshFeedSwitch.selectable(type, freshEnabled, onlyFoodEnabled, trendingEnabled, forYouEnabled)) {
            if (type == FeedType.FOR_YOU) return Choice(FeedType.FOLLOWS)
            if (type in LEFT_THE_APP && !prefs.contains(key(KEY_MOVED_LINE, pubkey))) {
                prefs.edit().putString(key(KEY_MOVED_LINE, pubkey), type.name).apply()
            }
            return fallback
        }
        return Choice(
            type = type,
            relayUrl = prefs.getString(key(KEY_RELAY_URL, pubkey), null),
            relaySetName = prefs.getString(key(KEY_RELAY_SET_NAME, pubkey), null),
            relaySetRelays = prefs.getString(key(KEY_RELAY_SET_RELAYS, pubkey), null)
                ?.split(",")?.filter { it.isNotBlank() }?.toSet() ?: emptySet(),
            listPubkey = prefs.getString(key(KEY_LIST_PUBKEY, pubkey), null),
            listDTag = prefs.getString(key(KEY_LIST_DTAG, pubkey), null),
        )
    }

    /**
     * The feed [pubkey] was moved from, while the line that says so hasn't been
     * shown: OnlyFood or Trending, else null. Kept apart from the saved choice:
     * it waits while Fresh is off or doesn't answer, also when another feed is
     * picked in the meantime.
     */
    fun movedFrom(pubkey: String): FeedType? =
        prefs.getString(key(KEY_MOVED_LINE, pubkey), null)?.let { name -> LEFT_THE_APP.firstOrNull { it.name == name } }

    /** The line was on screen: never again for [pubkey]. */
    fun movedLineShown(pubkey: String) {
        if (movedFrom(pubkey) != null) prefs.edit().putString(key(KEY_MOVED_LINE, pubkey), LINE_SHOWN).apply()
    }

    /** Has [migrate] run on this device? */
    val isMigrated: Boolean get() = prefs.getBoolean(KEY_MIGRATED, false)

    /** Did [pubkey] get Fresh as its default? */
    fun hasFreshDefaultMarker(pubkey: String): Boolean = prefs.getBoolean(key(KEY_FRESH_DEFAULT, pubkey), false)

    /**
     * The one-time write, before any sign-in can add an account. [activePubkey]
     * is the account the device's saved choice belonged to. On a fresh install
     * there is no account, so every account that follows is a new sign-in.
     */
    fun migrate(accounts: List<String>, activePubkey: String?) {
        if (isMigrated) return
        val editor = prefs.edit()
        for (pubkey in (accounts + listOfNotNull(activePubkey)).distinct()) {
            if (prefs.contains(key(KEY_TYPE, pubkey)) || hasFreshDefaultMarker(pubkey)) continue
            if (pubkey == activePubkey && prefs.contains(KEY_TYPE)) {
                for (name in CHOICE_KEYS) {
                    prefs.getString(name, null)?.let { editor.putString(key(name, pubkey), it) }
                }
            } else {
                // What this account had before Fresh, whatever is switched on now.
                editor.putString(key(KEY_TYPE, pubkey), FeedType.ONLY_FOOD.name)
            }
        }
        for (name in CHOICE_KEYS) editor.remove(name)
        // commit, not apply: the flag must be on disk before a sign-in is.
        editor.putBoolean(KEY_MIGRATED, true).commit()
    }

    /** The account was removed from the device. Added again, it is a new sign-in. */
    fun forget(pubkey: String) {
        val editor = prefs.edit().remove(key(KEY_FRESH_DEFAULT, pubkey)).remove(key(KEY_MOVED_LINE, pubkey))
        for (name in CHOICE_KEYS) editor.remove(key(name, pubkey))
        editor.apply()
    }

    companion object {
        const val PREFS_NAME = "wisp_feed"

        /** The feed for whoever has no choice that can be honoured. Never OnlyFood or Trending. */
        fun fallback(freshEnabled: Boolean = FeatureFlags.FRESH_FEED_ENABLED): FeedType =
            if (freshEnabled) FeedType.FRESH else FeedType.FOLLOWS

        /**
         * The feed [choice] opens: its own, or [fallback] when the relay, relay
         * set or list it names is gone. [hasList] asks for one of the account's lists.
         */
        fun opens(
            choice: Choice,
            freshEnabled: Boolean = FeatureFlags.FRESH_FEED_ENABLED,
            hasList: (pubkey: String, dTag: String) -> Boolean,
        ): FeedType {
            val target = when (choice.type) {
                FeedType.RELAY ->
                    if (choice.relaySetName != null) choice.relaySetRelays.isNotEmpty() else choice.relayUrl != null
                FeedType.LIST ->
                    choice.listPubkey != null && choice.listDTag != null && hasList(choice.listPubkey, choice.listDTag)
                else -> true
            }
            return if (target) choice.type else fallback(freshEnabled)
        }

        // Per account with a `_<pubkey>` suffix; the bare names are the old
        // device-wide choice, read once by [migrate].
        private const val KEY_TYPE = "last_feed_type"
        private const val KEY_RELAY_URL = "last_relay_url"
        private const val KEY_RELAY_SET_NAME = "last_relay_set_name"
        private const val KEY_RELAY_SET_RELAYS = "last_relay_set_relays"
        private const val KEY_LIST_PUBKEY = "last_list_pubkey"
        private const val KEY_LIST_DTAG = "last_list_dtag"
        private val CHOICE_KEYS = listOf(
            KEY_TYPE, KEY_RELAY_URL, KEY_RELAY_SET_NAME, KEY_RELAY_SET_RELAYS, KEY_LIST_PUBKEY, KEY_LIST_DTAG,
        )

        private const val KEY_FRESH_DEFAULT = "fresh_default_applied"
        private val LEFT_THE_APP = listOf(FeedType.ONLY_FOOD, FeedType.TRENDING)

        // The feed's name until the line was shown.
        private const val KEY_MOVED_LINE = "moved_to_fresh_line"
        private const val LINE_SHOWN = "shown"
        private const val KEY_MIGRATED = "fresh_default_migration_v1_done"

        private fun key(name: String, pubkey: String) = "${name}_$pubkey"
    }
}
