package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.NostrEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Where kinds 1 and 1111 mix, a reply may not name the conversation root. The thread
 * takes it in by the event it answers, see [answersHeldEvent].
 */
class ThreadHeldReplyTest {
    private val held = setOf("root", "comment")

    private fun event(kind: Int, vararg tags: List<String>) = NostrEvent(
        id = "reply", pubkey = "pk", created_at = 0, kind = kind, tags = tags.toList(), content = "", sig = ""
    )

    @Test fun kind1ReplyToAHeldCommentJoinsTheThread() {
        // The shape of a real one: the comment is marked as the root.
        assertTrue(answersHeldEvent(event(1, listOf("e", "comment", "", "root"), listOf("p", "friend")), held))
        assertTrue(answersHeldEvent(event(1, listOf("e", "elsewhere", "", "root"), listOf("e", "comment", "", "reply")), held))
    }

    @Test fun commentRootedPartwayDownJoinsTheThread() {
        val midThread = event(
            Nip22.KIND_COMMENT,
            listOf("E", "elsewhere"), listOf("K", "1"), listOf("e", "comment", "", "friend"), listOf("k", "1"),
        )
        assertTrue(answersHeldEvent(midThread, held))
    }

    @Test fun replyToAnotherConversationStaysOut() {
        assertFalse(answersHeldEvent(event(1, listOf("e", "elsewhere", "", "root")), held))
        // It cites the thread's root but answers something that isn't here.
        assertFalse(answersHeldEvent(event(1, listOf("e", "root", "", "root"), listOf("e", "elsewhere", "", "reply")), held))
        assertFalse(answersHeldEvent(event(1), held))
    }

    @Test fun quotesMentionsAndOtherKindsStayOut() {
        assertFalse(answersHeldEvent(event(1, listOf("q", "comment"), listOf("e", "comment")), held))
        assertFalse(answersHeldEvent(event(1, listOf("e", "comment", "", "mention")), held))
        assertFalse(answersHeldEvent(event(7, listOf("e", "comment")), held))
    }
}
