package cooking.zap.app.bites

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import java.io.File
import java.io.IOException

/**
 * The shots of a Bite that isn't posted yet, in the app's own storage, one folder per account.
 * They are kept until the Bite is live or discarded, and stay out of the phone's backups.
 *
 * A shot is recorded to [inProgress] and gets its number once it's finished. When the app was
 * closed between the two, the next [open] does it. So open them once, and never during a shot.
 * What can't be read stays in the folder until the cook says it may go.
 *
 * The screens see it change. For one caller at a time, and [open] reads every file, so not on the
 * main thread.
 */
class BiteShots private constructor(private val folder: File) {
    data class Shot(val file: File, val seconds: Double)

    private val _shots = mutableStateListOf<Shot>()
    val shots: List<Shot> get() = _shots.toList()

    private val _unreadable = mutableStateListOf<File>()
    /** Found by [open], but not readable now. It may be later. */
    val unreadable: List<File> get() = _unreadable.toList()

    val seconds: Double get() = _shots.sumOf { it.seconds }
    /** How long the next shot may be. */
    val left: Double get() = maxOf(0.0, LONGEST - seconds)
    /** A file is a frame longer or shorter than what was asked for, so the end isn't exact. */
    val isFull: Boolean get() = left < 0.1
    val isLongEnough: Boolean get() = seconds >= SHORTEST
    /** Where each shot ends on the time bar, 0 to 1. */
    val ends: List<Double> get() = _shots.runningFold(0.0) { sum, shot -> sum + shot.seconds }.drop(1).map { minOf(1.0, it / LONGEST) }

    /** Where the camera records to. It isn't a shot until [keep]. */
    val inProgress = File(folder, RECORDING)
    val hasLeftover: Boolean get() = inProgress.exists()

    /** The shots put together. Made again each time, so an old or half a one is never used. */
    val finished = File(folder, "bite.mp4")

    /** The recording has ended: it becomes the last shot. */
    fun keep(seconds: Double) {
        // Counted from what's in the folder, so that an unreadable shot is never written over.
        val last = filesIn(folder).mapNotNull(::number).maxOrNull() ?: 0
        val file = File(folder, "${last + 1}.mp4")
        if (!inProgress.renameTo(file)) throw IOException("Couldn't keep the shot")
        _shots += Shot(file, seconds)
    }

    /**
     * Before a shot, [inProgress] has to be free. What's left there becomes a shot, and only goes
     * when it has no [length]: the cook was told that it didn't record. Throws if it can't be kept.
     */
    fun clear(length: Double?) {
        makeFolder(folder)
        if (!hasLeftover) return
        if (length != null && length > 0) keep(length) else delete(inProgress)
    }

    /** The readable shots stay. */
    fun deleteUnreadable() {
        while (_unreadable.isNotEmpty()) {
            delete(_unreadable.last())
            _unreadable.removeAt(_unreadable.lastIndex)
        }
    }

    fun deleteLast() {
        delete((_shots.lastOrNull() ?: return).file)
        _shots.removeAt(_shots.lastIndex)
    }

    /** Once the Bite is live or discarded. Takes the unreadable ones too. The folder stays. */
    fun deleteAll() {
        empty(folder)
        _shots.clear()
        _unreadable.clear()
    }

    companion object {
        /** In seconds, for all shots together. A chosen video has limits of its own. */
        const val LONGEST = 15.0
        const val SHORTEST = 1.0
        private const val RECORDING = "recording.mp4"

        /** Holds every account's folder. Android leaves this place out of backups. */
        fun root(context: Context) = File(context.noBackupFilesDir, "bite_shots")

        fun folder(root: File, pubkey: String) = File(root, pubkey)

        /**
         * Throws when the phone can't store anything there. [length] reads how many seconds a
         * file lasts, and gives null for one that can't be played.
         */
        fun open(folder: File, length: (File) -> Double?): BiteShots {
            makeFolder(folder)
            return BiteShots(folder).apply {
                for (file in filesIn(folder).filter { number(it) != null }.sortedBy(::number)) {
                    val seconds = length(file)
                    if (seconds != null && seconds > 0) _shots += Shot(file, seconds) else _unreadable += file
                }
                // The app was closed before `keep`, or halfway through the shot.
                if (!hasLeftover) return@apply
                val seconds = length(inProgress)
                if (seconds != null && seconds > 0) keep(seconds) else _unreadable += inProgress
            }
        }

        /** Whether something was recorded, chosen or written, and not posted. Doesn't open anything. */
        fun isWaiting(folder: File): Boolean = folder.listFiles().orEmpty().any {
            number(it) != null || it.name == RECORDING || it.name == BiteDraft.NAME || it.name in CHOSEN
        }

        // A chosen video, instead of shots.

        private const val CHOSEN_MP4 = "chosen.mp4"
        private const val CHOSEN_MOV = "chosen.mov"
        private val CHOSEN = listOf(CHOSEN_MP4, CHOSEN_MOV)

        fun chosen(folder: File): File? = CHOSEN.map { File(folder, it) }.firstOrNull { it.exists() }

        /** Moves [file] there, over the one before. When that fails, the one before is still there. */
        fun setChosen(file: File, isQuickTime: Boolean, folder: File) {
            // There may be no shots, so also no folder yet.
            makeFolder(folder)
            val place = File(folder, if (isQuickTime) CHOSEN_MOV else CHOSEN_MP4)
            if (!file.renameTo(place)) throw IOException("Couldn't keep the video")
            CHOSEN.map { File(folder, it) }.filter { it != place }.forEach(::delete)
        }

        fun deleteChosen(folder: File) = CHOSEN.forEach { File(folder, it).delete() }

        /** Everything in it goes, also the draft. The folder stays, so that the next shot has a place. */
        fun empty(folder: File) = filesIn(folder).forEach(::delete)

        /** The account leaves this phone. */
        fun forget(root: File, pubkey: String) {
            if (pubkey.isNotEmpty()) folder(root, pubkey).deleteRecursively()
        }

        private fun number(file: File): Int? = file.name.removeSuffix(".mp4").takeIf { it != file.name }?.toIntOrNull()

        /** Throws when the folder can't be read: that must not look like having no shots. */
        private fun filesIn(folder: File): List<File> =
            folder.listFiles()?.toList() ?: throw IOException("Couldn't read the shots")

        private fun makeFolder(folder: File) {
            if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) throw IOException("Couldn't make a place for the shots")
        }

        private fun delete(file: File) {
            if (!file.delete() && file.exists()) throw IOException("Couldn't delete ${file.name}")
        }
    }
}
