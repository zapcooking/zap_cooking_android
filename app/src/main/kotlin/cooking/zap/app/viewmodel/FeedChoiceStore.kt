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
 * - An account that never picked lands on Fresh, but only when it signed in
 *   after [migrate] ran. Every account already on the device then keeps the
 *   feed it had: the device's saved choice for the active account, OnlyFood
 *   for the rest (what switching to them showed).
 * - A saved choice that can't be honoured (an unknown name, a relay or list
 *   that is gone, Fresh while the flag is off) is [LEGACY_DEFAULT], not
 *   Fresh: that account did choose.
 *
 * The marker (`fresh_default_applied_<pubkey>`) records that an account got
 * Fresh as its default. If the device flag is ever lost and [migrate] runs
 * again, marked accounts are skipped, so it can't move a new user who never
 * picked a feed back to OnlyFood.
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
     * writes the marker. Null: nobody is signed in.
     */
    fun landing(pubkey: String?, freshEnabled: Boolean = FeatureFlags.FRESH_FEED_ENABLED): Choice {
        if (pubkey == null) return Choice(LEGACY_DEFAULT)
        val savedName = prefs.getString(key(KEY_TYPE, pubkey), null)
        if (savedName == null) {
            // Never picked. Fresh only once the one-time write has run, so
            // this account is known to be new.
            if (!freshEnabled || !isMigrated) return Choice(LEGACY_DEFAULT)
            prefs.edit().putBoolean(key(KEY_FRESH_DEFAULT, pubkey), true).apply()
            return Choice(FeedType.FRESH)
        }
        val type = FeedType.entries.firstOrNull { it.name == savedName }
        if (type == null || (type == FeedType.FRESH && !freshEnabled)) return Choice(LEGACY_DEFAULT)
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
                editor.putString(key(KEY_TYPE, pubkey), LEGACY_DEFAULT.name)
            }
        }
        for (name in CHOICE_KEYS) editor.remove(name)
        // commit, not apply: the flag must be on disk before a sign-in is.
        editor.putBoolean(KEY_MIGRATED, true).commit()
    }

    /** The account was removed from the device. Added again, it is a new sign-in. */
    fun forget(pubkey: String) {
        val editor = prefs.edit().remove(key(KEY_FRESH_DEFAULT, pubkey))
        for (name in CHOICE_KEYS) editor.remove(key(name, pubkey))
        editor.apply()
    }

    companion object {
        const val PREFS_NAME = "wisp_feed"

        /** The landing feed before Fresh, and the fallback for a choice that can't be honoured. */
        val LEGACY_DEFAULT = FeedType.ONLY_FOOD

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
        private const val KEY_MIGRATED = "fresh_default_migration_v1_done"

        private fun key(name: String, pubkey: String) = "${name}_$pubkey"
    }
}
