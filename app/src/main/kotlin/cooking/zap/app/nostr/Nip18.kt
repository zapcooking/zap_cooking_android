package cooking.zap.app.nostr

object Nip18 {
    fun buildRepostTags(event: NostrEvent, relayUrl: String = ""): List<List<String>> {
        val hint = RelayHints.sanitize(relayUrl)
        val tags = mutableListOf<List<String>>()
        tags.add(listOf("e", event.id, hint))
        tags.add(if (hint.isNotEmpty()) listOf("p", event.pubkey, hint) else listOf("p", event.pubkey))
        if (event.kind != 1) {
            tags.add(listOf("k", event.kind.toString()))
        }
        return tags
    }

    fun buildQuoteTags(event: NostrEvent, relayUrl: String = ""): List<List<String>> {
        val hint = RelayHints.sanitize(relayUrl)
        val tags = mutableListOf<List<String>>()
        tags.add(listOf("q", event.id, hint, event.pubkey))
        tags.add(if (hint.isNotEmpty()) listOf("p", event.pubkey, hint) else listOf("p", event.pubkey))
        return tags
    }

    fun appendNoteUri(content: String, eventIdHex: String, relayHints: List<String> = emptyList(), authorHex: String? = null): String {
        val cleanHints = relayHints.mapNotNull { RelayHints.sanitizeOrNull(it) }.distinct()
        val nevent = Nip19.neventEncode(eventIdHex.hexToByteArray(), cleanHints, authorHex?.hexToByteArray())
        return "$content\nnostr:$nevent"
    }
}
