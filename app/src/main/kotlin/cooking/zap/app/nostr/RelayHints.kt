package cooking.zap.app.nostr

import cooking.zap.app.fresh.FeedRelay
import java.net.URI

/**
 * Shared validation and sanitization for public Nostr relay hint URLs embedded
 * in event tags (`e`, `p`, `q`, `a`, `E`, `A`) and NIP-19 `nevent` relays.
 *
 * Only public `wss://` relay URLs may be emitted as hints. Private/members-only
 * relays (such as `wss://pantry.zap.cooking`) and the curated feed relay
 * (`wss://feed.zap.cooking`) are never leaked into outgoing tags.
 */
object RelayHints {
    private val PRIVATE_HINT_HOSTS = setOf(
        "pantry.zap.cooking",
    )

    private val IP_HOST_REGEX = Regex("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$")

    /**
     * Validate [raw] as a public `wss://` relay hint URL.
     *
     * Rejects non-`wss://` schemes, explicit ports, userinfo, fragments,
     * whitespace/control chars, localhost/local domains, IP literals, the
     * curated feed relay ([FeedRelay.mayBeHint]), and private/members-only
     * relays (`pantry.zap.cooking`).
     *
     * Returns a normalized `wss://` URL (lowercased scheme & host, no trailing
     * slash) or `""` if invalid or excluded.
     */
    fun sanitize(raw: String?): String {
        val trimmed = raw?.trim() ?: return ""
        if (trimmed.isEmpty()) return ""
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 }) return ""

        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return ""
        if (!uri.scheme.equals("wss", ignoreCase = true)) return ""
        if (uri.userInfo != null || uri.fragment != null) return ""
        if (uri.port != -1) return ""

        val rawAuthority = uri.rawAuthority ?: return ""
        if (':' in rawAuthority || '[' in rawAuthority || ']' in rawAuthority || '@' in rawAuthority) {
            return ""
        }

        val host = uri.host?.lowercase()?.trimEnd('.') ?: return ""
        if (host.isEmpty() || '.' !in host || host.startsWith('.') || ".." in host) return ""
        if (host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal") ||
            host.endsWith(".lan") ||
            host.endsWith(".home.arpa")
        ) {
            return ""
        }
        if (IP_HOST_REGEX.matches(host)) return ""
        if (!FeedRelay.mayBeHint(trimmed)) return ""
        if (host in PRIVATE_HINT_HOSTS) return ""

        val path = uri.rawPath.orEmpty().trimEnd('/')
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return "wss://$host$path$query"
    }

    /** Same as [sanitize], returning `null` instead of `""` when invalid/excluded. */
    fun sanitizeOrNull(raw: String?): String? = sanitize(raw).ifEmpty { null }

    /** True when [raw] is a valid public `wss://` relay hint URL. */
    fun isValidHintUrl(raw: String?): Boolean = sanitize(raw).isNotEmpty()
}
