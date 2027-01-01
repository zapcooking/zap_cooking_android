package cooking.zap.app.repo

import android.content.SharedPreferences
import android.util.Log
import cooking.zap.app.nostr.NostrEvent
import java.util.concurrent.ConcurrentHashMap

/**
 * Which private replies and reactions the open account sent or received. All accounts on this
 * phone share the saved posts, and a private one belongs only to the accounts that had it.
 *
 * Earlier versions saved them without a record of who received them. [giveOlderOnce] finds that
 * out once, at the update. What it can't place stays hidden until the inbox of an account
 * delivers it again. Nothing is deleted for it.
 *
 * This only decides what is shown. That nothing about a private post goes out publicly is up to
 * [EventRepository.isPrivate], which doesn't ask whose it is.
 */
class PrivatePostAccounts(pubkeyHex: String?, private val openPrefs: (String) -> SharedPreferences) {
    private class Account(val pubkey: String?, val prefs: SharedPreferences) {
        val ids: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply {
            addAll(prefs.getStringSet(KEY, null).orEmpty())
        }
    }

    @Volatile private var open = load(pubkeyHex)

    private fun load(pubkeyHex: String?) = Account(pubkeyHex, openPrefs("wisp_private_posts_${pubkeyHex ?: "anon"}"))

    /** [account] sent or received [eventId]. It may not be the open one any more. */
    fun add(eventId: String, account: String) {
        synchronized(LOCK) { adding(setOf(eventId), account)?.apply() }
    }

    /** Null when all of [eventIds] are saved already. */
    private fun adding(eventIds: Set<String>, account: String): SharedPreferences.Editor? {
        val owner = open.takeIf { it.pubkey == account } ?: load(account)
        // Read again: a second open copy of the app may have added to it.
        val saved = owner.prefs.getStringSet(KEY, null).orEmpty()
        owner.ids.addAll(saved + eventIds)
        return if (saved.containsAll(eventIds)) null else owner.prefs.edit().putStringSet(KEY, saved + eventIds)
    }

    /**
     * Gives each private post an earlier version saved to the account it was sent to. Runs before
     * anything saved is read and before the inbox connects, and never again once it has finished:
     * one that arrives later goes to the account whose inbox has it. An interrupted run starts
     * again, with only the posts saved before the first try.
     *
     * @param saved the private posts saved before a time in seconds, each with the author of the
     * post it answers, or null when that one isn't saved.
     */
    fun giveOlderOnce(saved: (before: Long) -> List<Pair<NostrEvent, String?>>) {
        synchronized(LOCK) {
            val state = openPrefs("wisp_private_posts")
            if (state.getBoolean(OLDER_DONE, false)) return
            val before = state.getLong(OLDER_BEFORE, 0).takeIf { it > 0 } ?: (System.currentTimeMillis() / 1000).also {
                if (!state.edit().putLong(OLDER_BEFORE, it).commit()) return
            }
            try {
                val received = saved(before).groupBy({ (post, author) -> author ?: post.onlyNamed() }, { (post, _) -> post.id })
                for ((account, ids) in received) {
                    if (account != null && adding(ids.toSet(), account)?.commit() == false) return
                }
                state.edit().putBoolean(OLDER_DONE, true).commit()
            } catch (e: Exception) {
                Log.w("PrivatePostAccounts", "giveOlderOnce failed, tried again at the next start: ${e.message}")
            }
        }
    }

    private fun NostrEvent.onlyNamed(): String? =
        tags.filter { it.size >= 2 && it[0] == "p" }.map { it[1] }.distinct().singleOrNull()

    /** False for a private post the open account neither sent nor, as far as is known, received. */
    fun mayShow(event: NostrEvent): Boolean {
        if (!event.isUnsignedPrivate()) return true
        val account = open
        return account.pubkey != null && (event.pubkey == account.pubkey || event.id in account.ids)
    }

    fun reload(pubkeyHex: String?) {
        synchronized(LOCK) { open = load(pubkeyHex) }
    }

    private companion object {
        const val KEY = "ids"
        const val OLDER_BEFORE = "older_before"
        const val OLDER_DONE = "older_done"

        /** One for all: the app can be open twice, with the same files. */
        val LOCK = Any()
    }
}
