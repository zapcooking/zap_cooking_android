package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import cooking.zap.app.nostr.GroceryEvents
import cooking.zap.app.nostr.GroceryEvents.GroceryList
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/**
 * Where changes to grocery lists wait on the phone until a relay has them, so closing the
 * app doesn't lose them. Kept apart for each account: one's changes are never read, signed
 * or sent by another.
 */
interface UnsentGroceryStore {
    /** What [write] was last given for this account, or null. */
    fun read(author: String): String?
    /** Null when nothing is waiting. Throws when it can't be kept. */
    fun write(author: String, text: String?)
}

/** Encrypted with a key that never leaves this phone, in a file per account. The planner keeps its own with another [file]. */
class EncryptedUnsentGroceryStore(
    private val context: Context,
    private val file: String = "wisp_unsent_grocery",
) : UnsentGroceryStore {

    private val opened = ConcurrentHashMap<String, SharedPreferences>()

    private fun prefs(author: String) = opened.getOrPut(author) {
        EncryptedSharedPreferences.create(
            context,
            "${file}_$author",
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    override fun read(author: String): String? = prefs(author).getString(KEY, null)

    override fun write(author: String, text: String?) {
        // Not apply(): the app may be closed before that gets to it. Never called on the main thread.
        check(prefs(author).edit().putString(KEY, text).commit()) { "not written" }
    }

    private companion object {
        const val KEY = "lists"
    }
}

/** One list with changes that no relay is known to have. */
data class UnsentList(
    val mine: GroceryList,
    /** The version [mine] was changed from. Null when no relay ever had one. */
    val base: GroceryList?,
    val version: ListVersion,
    val sent: List<SentList>,
    val keptAfter: Long,
    val keptItems: List<String>,
) {
    /** The saved form. The lists use the same payload as on relays, so every field in it is kept. */
    @Serializable
    private data class Stored(
        val id: String,
        val mine: StoredList,
        val base: StoredList? = null,
        val at: Long = 0,
        val versionId: String = "",
        val sent: List<StoredSent> = emptyList(),
        val keptAfter: Long = 0,
        val keptItems: List<String> = emptyList(),
    )

    @Serializable
    private data class StoredList(val payload: String, val links: List<String> = emptyList())

    @Serializable
    private data class StoredSent(val at: Long, val versionId: String, val list: StoredList, val added: List<String> = emptyList())

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        private fun GroceryList.stored() = StoredList(GroceryEvents.encodePayload(this), recipeLinks)
        private fun StoredList.list(id: String) = GroceryEvents.decodePayload(payload, id, links).copy(id = id)

        fun encode(lists: List<UnsentList>): String? = if (lists.isEmpty()) null else json.encodeToString(
            lists.map { u ->
                Stored(
                    id = u.mine.id,
                    mine = u.mine.stored(),
                    base = u.base?.stored(),
                    at = u.version.at,
                    versionId = u.version.id,
                    sent = u.sent.map { StoredSent(it.version.at, it.version.id, it.list.stored(), it.added) },
                    keptAfter = u.keptAfter,
                    keptItems = u.keptItems,
                )
            },
        )

        /** Throws when [text] can't be read. */
        fun decode(text: String): List<UnsentList> = json.decodeFromString<List<Stored>>(text).map { s ->
            UnsentList(
                mine = s.mine.list(s.id),
                base = s.base?.list(s.id),
                version = ListVersion(s.at, s.versionId),
                sent = s.sent.map { SentList(ListVersion(it.at, it.versionId), it.list.list(s.id), it.added) },
                keptAfter = s.keptAfter,
                keptItems = s.keptItems,
            )
        }
    }
}
