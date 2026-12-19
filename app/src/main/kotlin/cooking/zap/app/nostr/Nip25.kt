package cooking.zap.app.nostr

object Nip25 {
    fun buildReactionTags(
        targetEvent: NostrEvent,
        relayHint: String = "",
    ): List<List<String>> {
        val hint = RelayHints.sanitize(relayHint)
        val tags = mutableListOf<List<String>>()
        tags.add(listOf("e", targetEvent.id, hint, targetEvent.pubkey))
        tags.add(
            if (hint.isNotEmpty()) listOf("p", targetEvent.pubkey, hint)
            else listOf("p", targetEvent.pubkey)
        )
        if (targetEvent.kind in 30000..39999) {
            val dTag = targetEvent.tags.firstOrNull { it.size >= 2 && it[0] == "d" }?.get(1)
            if (dTag != null) {
                val coordinate = "${targetEvent.kind}:${targetEvent.pubkey}:$dTag"
                tags.add(
                    if (hint.isNotEmpty()) listOf("a", coordinate, hint)
                    else listOf("a", coordinate)
                )
            }
        }
        tags.add(listOf("k", targetEvent.kind.toString()))
        return tags
    }

    fun buildReactionTagsWithEmoji(
        targetEvent: NostrEvent,
        emoji: CustomEmoji,
        relayHint: String = "",
    ): List<List<String>> {
        val tags = buildReactionTags(targetEvent, relayHint).toMutableList()
        tags.add(Nip30.buildEmojiTag(emoji))
        return tags
    }
}
