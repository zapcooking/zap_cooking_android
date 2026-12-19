package cooking.zap.app.relay

/**
 * Relays that connect but never answer. One may hold a newer record, so a save stops for
 * it. If it's still silent when the cook taps Try again, saves go on without it until they
 * sign out or the app restarts: otherwise a dead relay would stop them for good. Same rules
 * as web's `silentRelays.ts`.
 */
class SilentRelays {
    /** Saves don't stop for these any more. */
    private val skipped = HashSet<String>()
    /** What the last save stopped for. */
    private var stoppedFor: Set<String> = emptySet()

    /** Relays there's no need to wait for. */
    @Synchronized
    fun skipped(): Set<String> = skipped.toSet()

    /**
     * Call after each read before a save. False when it has to stop. [enough]: the relays
     * that did answer are enough to load by. [tapped]: the cook tapped Try again for this save.
     */
    @Synchronized
    fun goOn(enough: Boolean, silent: List<String>, tapped: Boolean): Boolean {
        val quiet = if (enough) silent.toSet() - skipped else emptySet()
        if (enough && quiet.all { tapped && it in stoppedFor }) {
            skipped += quiet
            stoppedFor = emptySet()
            return true
        }
        stoppedFor = quiet
        return false
    }

    @Synchronized
    fun clear() {
        skipped.clear()
        stoppedFor = emptySet()
    }
}
