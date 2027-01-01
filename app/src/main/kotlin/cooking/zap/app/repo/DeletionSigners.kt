package cooking.zap.app.repo

import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Who asked for which posts to be deleted (NIP-09), kept in [file]. A request says who signed it,
 * but not who wrote the posts it names, and it can arrive before them. So each id is kept with
 * the signer, and whoever looks up a post compares that with its author.
 *
 * One line per pair, oldest first. New ones are added at the end. A line that was cut off, for
 * example because the phone turned off, is skipped.
 *
 * @param isOwn an account on this phone. What it deleted is never dropped.
 * @param isFollowed someone the member follows. Theirs are dropped after those of everyone else.
 */
class DeletionSigners(
    private val file: File,
    private val isOwn: (String) -> Boolean,
    private val isFollowed: (String) -> Boolean,
    private val limit: Int = LIMIT,
) {
    private val pairs = LinkedHashSet<String>()
    private var isLoaded = false
    /** The file is there but can't be read right now, so it isn't written anew. */
    private var isUnread = false
    /** Something couldn't be saved. The next save writes everything. */
    private var isIncomplete = false

    /** Reads the file, once. The first question does it too, but may be asked on the main thread. */
    @Synchronized
    fun load() {
        if (isLoaded) return
        isLoaded = true
        try {
            if (!file.exists()) return
            file.useLines { lines -> lines.filterTo(pairs) { PAIR.matches(it) } }
        } catch (e: Exception) {
            isUnread = true
            Log.w(TAG, "Couldn't read the deletion requests: ${e.message}")
        }
    }

    @Synchronized
    fun has(id: String, signer: String): Boolean {
        load()
        return "$id $signer" in pairs
    }

    /** [signer] asked for [ids] to be deleted. Anything that isn't the id of a post is left out. */
    @Synchronized
    fun add(ids: Collection<String>, signer: String) {
        load()
        val new = ids.map { "$it $signer" }.filter { PAIR.matches(it) && pairs.add(it) }
        if (new.isEmpty()) return
        val isFull = pairs.size > limit && makeRoom()
        try {
            if ((isFull || isIncomplete) && !isUnread) {
                writeAll()
            } else {
                // The line break comes first: the last line may have been cut off.
                FileOutputStream(file, true).use { out -> out.write(new.joinToString("") { "\n$it" }.toByteArray()) }
            }
        } catch (e: Exception) {
            isIncomplete = true
            Log.w(TAG, "Couldn't save a deletion request: ${e.message}")
        }
    }

    /** Drops the oldest, and some more than needed, or the next request would have to do it again. */
    private fun makeRoom(): Boolean {
        val (followed, strangers) = pairs.filterNot { isOwn(signerOf(it)) }.partition { isFollowed(signerOf(it)) }
        val dropped = (strangers + followed).take(pairs.size - limit * 9 / 10)
        pairs.removeAll(dropped.toHashSet())
        return dropped.isNotEmpty()
    }

    private fun writeAll() {
        val new = File(file.path + ".new")
        new.bufferedWriter().use { out ->
            for (pair in pairs) {
                out.write(pair)
                out.write("\n")
            }
        }
        if (!new.renameTo(file)) throw java.io.IOException("not renamed")
        isIncomplete = false
    }

    private fun signerOf(pair: String) = pair.substringAfter(' ')

    companion object {
        private const val TAG = "DeletionSigners"
        /** About 6.5 MB. */
        const val LIMIT = 50_000
        private val PAIR = Regex("[0-9a-f]{64} [0-9a-f]{64}")
    }
}
