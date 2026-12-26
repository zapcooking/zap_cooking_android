package cooking.zap.app.nostr

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

object Nip37 {
    const val KIND_DRAFT = 31234

    /** In a draft's encrypted part only: the reply was set to private. Never published. */
    const val PRIVATE_REPLY_TAG = "private-reply"

    fun isPrivateReply(draft: Draft): Boolean = draft.tags.any { it.firstOrNull() == PRIVATE_REPLY_TAG }

    private val json = Json { ignoreUnknownKeys = true }

    data class Draft(
        val dTag: String,
        val kind: Int,
        val content: String,
        val tags: List<List<String>>,
        val createdAt: Long,
        val wrapperEventId: String = "",
        /** Web's "recipe" or "article", which both have kind 30023. */
        val type: String? = null,
        /** When relays drop it (NIP-40), in seconds. */
        val expiresAt: Long? = null,
    ) {
        /**
         * Whether the note composer can open this draft and save it back as what it was. Anything
         * else (an article, a reply whose parent can't be read) would be overwritten by a plain
         * note under the same d tag.
         */
        val isEditable: Boolean
            get() = when {
                extractReplyTargetContext(this) != null -> kind == 1 || kind == Nip22.KIND_COMMENT
                tags.any { it.size >= 2 && it[0] == "e" && it.getOrNull(3) != "mention" } -> false
                else -> kind in NoteDraft.KINDS
            }

        fun isExpired(nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean =
            expiresAt != null && expiresAt <= nowSeconds

        /** A NIP-23 article or recipe, or NIP-23's own draft kind. */
        val isArticle: Boolean get() = kind == 30023 || kind == 30024

        fun tagValue(name: String): String? =
            tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)?.takeIf { it.isNotBlank() }
    }

    fun newDraftId(): String = UUID.randomUUID().toString()

    /** How long relays keep a draft after its last save: 90 days, as on web. */
    const val RELAYS_KEEP_SECONDS = 90L * 86_400

    fun buildDraftTags(
        dTag: String,
        innerKind: Int,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): List<List<String>> {
        return listOf(
            listOf("d", dTag),
            listOf("k", innerKind.toString()),
            listOf("expiration", (nowSeconds + RELAYS_KEEP_SECONDS).toString())
        )
    }

    fun serializeDraftContent(
        pubkeyHex: String,
        innerKind: Int,
        content: String,
        tags: List<List<String>>
    ): String {
        return buildJsonObject {
            put("kind", JsonPrimitive(innerKind))
            put("pubkey", JsonPrimitive(pubkeyHex))
            put("created_at", JsonPrimitive(System.currentTimeMillis() / 1000))
            put("tags", buildJsonArray {
                for (tag in tags) {
                    add(buildJsonArray { for (t in tag) add(JsonPrimitive(t)) })
                }
            })
            put("content", JsonPrimitive(content))
        }.toString()
    }

    fun parseDraft(wrapperEvent: NostrEvent, decryptedJson: String): Draft? {
        fun wrapperTag(name: String) = wrapperEvent.tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)
        return try {
            val obj = json.parseToJsonElement(decryptedJson).jsonObject
            val kind = obj["kind"]?.jsonPrimitive?.content?.toIntOrNull()
                ?: wrapperTag("k")?.toIntOrNull()
                ?: 1
            val content = obj["content"]?.jsonPrimitive?.content ?: ""
            val tags = obj["tags"]?.jsonArray?.map { tagArr ->
                tagArr.jsonArray.map { it.jsonPrimitive.content }
            } ?: emptyList()
            val createdAt = obj["created_at"]?.jsonPrimitive?.content?.toLongOrNull()
                ?: wrapperEvent.created_at

            val dTag = wrapperTag("d") ?: return null

            Draft(
                dTag = dTag,
                kind = kind,
                content = content,
                tags = tags,
                createdAt = createdAt,
                wrapperEventId = wrapperEvent.id,
                type = wrapperTag("draft-type"),
                expiresAt = wrapperTag("expiration")?.toLongOrNull()?.takeIf { it > 0 },
            )
        } catch (_: Exception) {
            null
        }
    }

    data class ReplyTargetContext(
        val eventId: String,
        val stubEvent: NostrEvent,
        val replyRelayHint: String,
        val rootRelayHint: String,
        val rootAuthorPubkey: String?,
    )

    /**
     * Reconstruct reply context from a saved [draft]'s tags so resuming a draft
     * preserves validated `wss://` root/reply relay hints and author pubkeys even
     * when the parent event is not in the local event cache.
     */
    fun extractReplyTargetContext(draft: Draft): ReplyTargetContext? {
        val firstPTag = draft.tags
            .firstOrNull { it.size >= 2 && it[0] == "p" && it[1].isNotBlank() }
            ?.get(1)
            ?.trim()

        // NIP-22 comment reply draft
        val rootScopeNames = setOf("E", "A", "I", "K", "P")
        val hasNip22Root = draft.tags.any { it.size >= 2 && it[0] in setOf("E", "A", "I") && it[1].isNotBlank() }
        if (draft.kind == Nip22.KIND_COMMENT || hasNip22Root) {
            val eTag = draft.tags.firstOrNull { it.size >= 2 && it[0] == "e" && it[1].isNotBlank() }
                ?: return null
            val eventId = eTag[1]
            val replyHint = RelayHints.sanitize(eTag.getOrNull(2))
            val peerPubkey = eTag.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() } ?: firstPTag.orEmpty()
            val rootScopeTags = draft.tags.filter { it.size >= 2 && it[0] in rootScopeNames && it[1].isNotBlank() }
            val rootEOrA = rootScopeTags.firstOrNull { it[0] == "E" || it[0] == "A" }
            val rootHint = RelayHints.sanitize(rootEOrA?.getOrNull(2))
            val rootAuthor = rootScopeTags.firstOrNull { it[0] == "P" }?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                ?: rootScopeTags.firstOrNull { it[0] == "E" }?.getOrNull(3)?.trim()?.takeIf { it.isNotEmpty() }
            val stub = NostrEvent(
                id = eventId,
                pubkey = peerPubkey,
                created_at = 0L,
                kind = Nip22.KIND_COMMENT,
                tags = rootScopeTags,
                content = "",
                sig = ""
            )
            return ReplyTargetContext(
                eventId = eventId,
                stubEvent = stub,
                replyRelayHint = replyHint,
                rootRelayHint = rootHint,
                rootAuthorPubkey = rootAuthor,
            )
        }

        // NIP-10 reply draft: prefer marked "reply", fall back to marked "root"
        val replyTag = draft.tags
            .firstOrNull { it.size >= 4 && it[0] == "e" && it[3] == "reply" && it[1].isNotBlank() }
        val rootTag = draft.tags
            .firstOrNull { it.size >= 4 && it[0] == "e" && it[3] == "root" && it[1].isNotBlank() }
        val targetTag = replyTag ?: rootTag ?: return null

        val eventId = targetTag[1]
        val replyHint = RelayHints.sanitize(targetTag.getOrNull(2))
        val peerPubkey = targetTag.getOrNull(4)?.trim()?.takeIf { it.isNotEmpty() } ?: firstPTag.orEmpty()

        val stubTags: List<List<String>>
        val rootHint: String
        val rootAuthor: String?
        if (replyTag != null && rootTag != null && rootTag[1] != eventId) {
            rootHint = RelayHints.sanitize(rootTag.getOrNull(2))
            rootAuthor = rootTag.getOrNull(4)?.trim()?.takeIf { it.isNotEmpty() }
            val cleanRootTag = if (rootAuthor != null) {
                listOf("e", rootTag[1], rootHint, "root", rootAuthor)
            } else {
                listOf("e", rootTag[1], rootHint, "root")
            }
            stubTags = listOf(cleanRootTag)
        } else {
            // Direct reply to root: the target IS the root event, so its stub carries no self-root tag.
            rootHint = ""
            rootAuthor = null
            stubTags = emptyList()
        }

        val stub = NostrEvent(
            id = eventId,
            pubkey = peerPubkey,
            created_at = 0L,
            kind = 1,
            tags = stubTags,
            content = "",
            sig = ""
        )
        return ReplyTargetContext(
            eventId = eventId,
            stubEvent = stub,
            replyRelayHint = replyHint,
            rootRelayHint = rootHint,
            rootAuthorPubkey = rootAuthor,
        )
    }
}
