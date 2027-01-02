package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import cooking.zap.app.nostr.GroceryEvents
import cooking.zap.app.nostr.GroceryEvents.GroceryList
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID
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

/**
 * Encrypted with a key that never leaves this phone, in a file per account. The planner keeps its
 * own with another [file].
 *
 * Android can copy an app's files to a new phone, but not that key: what was copied can't be read
 * there, and can't be written either. So each phone has its own files, with its [PhoneFiles.id] in
 * the name, and never opens those of another. Backup rules can't leave them out instead: they take
 * whole names only, and the account is in these.
 */
class EncryptedUnsentGroceryStore internal constructor(
    private val files: PhoneFiles,
    private val file: String,
) : UnsentGroceryStore {

    constructor(context: Context, file: String = "wisp_unsent_grocery") : this(EncryptedPhoneFiles(context), file)

    private val opened = ConcurrentHashMap<String, SharedPreferences>()

    private fun prefs(author: String): SharedPreferences = opened[author] ?: synchronized(OPENING) {
        opened.getOrPut(author) { open("${file}_$author") }
    }

    /** Throws when this phone's file can't be opened right now. */
    private fun open(name: String): SharedPreferences {
        val own = files.open("${name}_${files.id()}")
        if (files.exists(name)) takeOver(name, own)
        return own
    }

    /**
     * Earlier versions had no phone in the name, so [earlier] can be from this phone or another. The
     * key works, as [own] is open: when this one still doesn't open it is from another phone, or
     * damaged. It's left as it is then, and tried again when the app is next opened.
     */
    private fun takeOver(earlier: String, own: SharedPreferences) {
        if (MOVED !in own) {
            // Not `in`: the entry stays there without a value once nothing waits any more.
            if (own.getString(KEY, null) != null) return
            val text = try {
                files.open(earlier).getString(KEY, null)
            } catch (e: Exception) {
                Log.w("UnsentStore", "An earlier file can't be read: ${e.javaClass.simpleName}")
                return
            }
            check(own.edit().putString(KEY, text).putBoolean(MOVED, true).commit()) { "not moved" }
        }
        files.delete(earlier)
    }

    override fun read(author: String): String? = prefs(author).getString(KEY, null)

    override fun write(author: String, text: String?) {
        // Not apply(): the app may be closed before that gets to it. Never called on the main thread.
        check(prefs(author).edit().putString(KEY, text).commit()) { "not written" }
    }

    private companion object {
        const val KEY = "lists"
        const val MOVED = "moved"
        /** Several screens have a store of their own for the same file. */
        val OPENING = Any()
    }
}

/** The files behind [EncryptedUnsentGroceryStore]. */
internal interface PhoneFiles {
    /** Names this phone. Another phone never has the same one, even with a copy of everything else. */
    fun id(): String
    fun exists(name: String): Boolean
    /** Makes it when it isn't there. Throws when it can't be read. */
    fun open(name: String): SharedPreferences
    fun delete(name: String)
}

internal class EncryptedPhoneFiles(private val context: Context) : PhoneFiles {
    override fun id(): String = phoneId(context.noBackupFilesDir)

    override fun exists(name: String) = File(context.dataDir, "shared_prefs/$name.xml").exists()

    override fun open(name: String): SharedPreferences = EncryptedSharedPreferences.create(
        context,
        name,
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    override fun delete(name: String) {
        context.deleteSharedPreferences(name)
    }
}

/**
 * Made once and kept in [dir], which Android never copies. A new one is made when it was damaged, as
 * when the phone lost power. Throws when it can't be kept.
 */
@Synchronized
internal fun phoneId(dir: File): String {
    val file = File(dir, "phone_id")
    if (file.exists()) file.readText().takeIf(PHONE_ID::matches)?.let { return it }
    val id = UUID.randomUUID().toString().replace("-", "")
    // Renamed once it's complete, so half an id is never read.
    val part = File(dir, "phone_id.part")
    part.writeText(id)
    check(part.renameTo(file)) { "phone id not kept" }
    return id
}

private val PHONE_ID = Regex("[0-9a-f]{32}")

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
