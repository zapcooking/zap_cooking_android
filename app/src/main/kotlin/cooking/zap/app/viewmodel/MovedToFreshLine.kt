package cooking.zap.app.viewmodel

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The line at the top of Fresh for an account whose saved feed was OnlyFood or Trending.
 * Once per account: it counts as shown when it was on screen, which is only
 * after Fresh loaded. It then stays until it is closed or the app is opened again
 * after [AWAY_MS] or more.
 */
class MovedToFreshLine(private val store: FeedChoiceStore) {
    private var pubkey: String? = null
    private var shown = false

    private val _from = MutableStateFlow<FeedType?>(null)

    /** The feed the account had, while its line is to be shown. */
    val from: StateFlow<FeedType?> = _from

    /** [pubkey] landed on its feed. Null: no account. */
    fun landed(pubkey: String?) {
        this.pubkey = pubkey
        shown = false
        _from.value = pubkey?.let(store::movedFrom)
    }

    fun onScreen() {
        if (_from.value == null || shown) return
        shown = true
        pubkey?.let(store::movedLineShown)
    }

    fun close() {
        onScreen()
        _from.value = null
    }

    /**
     * The app came back to the front after [awayMs]. A photo picker, a permission
     * question or a signer app also counts as leaving it, so a short time away
     * leaves the line where it is.
     */
    fun reopened(awayMs: Long) {
        if (shown && awayMs >= AWAY_MS) _from.value = null
    }

    companion object {
        const val AWAY_MS = 5 * 60_000L
    }
}
