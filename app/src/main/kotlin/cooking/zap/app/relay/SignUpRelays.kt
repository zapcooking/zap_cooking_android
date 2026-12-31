package cooking.zap.app.relay

/** What a relay did with sign-up's test event. */
data class ProbeResult(val url: String, val answer: Answer, val latencyMs: Long = 0, val reason: String = "") {
    enum class Answer {
        ACCEPTED,

        /** It answered, and doesn't take the event. */
        REFUSED,

        /** No answer in time, or no connection. */
        SILENT
    }
}

/**
 * Which relays a new account gets. Fresh only shows posts from relays it reads, so every new
 * account writes to two of those with different operators. Mirrors iOS `SignUpRelays`.
 */
object SignUpRelays {
    const val COUNT = 8
    const val FRESH_OPERATORS = 2

    /**
     * Always tested, in the order they're used when too few relays Fresh reads take the test.
     * Primal is last: Fresh reads it only through a setting on its server.
     */
    val ALWAYS_TESTED = listOf("wss://nos.lol", "wss://relay.snort.social", "wss://relay.primal.net")

    /**
     * The public relays Fresh reads, and who runs each. Two relays of one operator can go down
     * together, so they count once.
     */
    private val OPERATORS = mapOf(
        "wss://nos.lol" to "nos.lol",
        "wss://nostr.mom" to "nos.lol",
        "wss://relay.snort.social" to "snort",
        "wss://relay.primal.net" to "primal",
        "wss://relay.damus.io" to "damus",
    )

    fun freshOperator(url: String): String? = OPERATORS[RelayConfig.normalizeForCompare(url)]

    /**
     * Up to [COUNT] relays that took the test: one of each operator Fresh reads, then the
     * fastest others.
     *
     * With fewer than two such operators, relays from [ALWAYS_TESTED] fill up to two although
     * they didn't take the test: posts reach them once they're back. They go last, and one that
     * refused is only used when no silent one is left. No other relay is used untested.
     */
    fun choose(tested: List<ProbeResult>): List<String> {
        val accepted = tested.filter { it.answer == ProbeResult.Answer.ACCEPTED }
            .sortedBy { it.latencyMs }
            .map { it.url }
            .distinctBy(RelayConfig::normalizeForCompare)
        val first = accepted.filter { freshOperator(it) != null }.distinctBy(::freshOperator)
        val covered = first.map(::freshOperator)

        val refused = tested.filter { it.answer == ProbeResult.Answer.REFUSED }
            .map { RelayConfig.normalizeForCompare(it.url) }
        val untested = ALWAYS_TESTED.filter { freshOperator(it) !in covered }
            .sortedBy { it in refused } // Keeps the order otherwise.
            .take((FRESH_OPERATORS - covered.size).coerceAtLeast(0))

        return (first + (accepted - first.toSet())).take(COUNT - untested.size) + untested
    }
}
