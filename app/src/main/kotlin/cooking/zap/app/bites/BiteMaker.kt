package cooking.zap.app.bites

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Makes a Bite: the shots or a chosen video, then the finished clip with its caption and recipe.
 * The screens only show what this says.
 *
 * Every shot and change is saved at once, so leaving at any point loses nothing.
 *
 * Main thread only.
 */
class BiteMaker(
    val owner: String,
    private val folder: File,
    private val parts: Parts,
    /** On the main thread, and there until [close] is done. */
    private val scope: CoroutineScope,
    private val slowMs: Long = 5_000,
    private val askMs: Long = 4_000,
) {
    /** What it needs from the phone and the app. */
    class Parts(
        val rig: () -> BiteRig,
        /** How many seconds a file lasts, or null when it can't be played. */
        val length: (File) -> Double?,
        /** Bytes, or null when the phone doesn't say. */
        val room: () -> Long?,
        /** What kind of video it is. Throws [BiteUpload.Unusable] when it can't be used. */
        val check: suspend (File) -> String,
        /** How many of the relays we publish to have the event. */
        val find: suspend (NostrEvent) -> Int,
        val join: suspend (List<BiteShots.Shot>, File) -> Unit,
        /** The tag naming the app, if the cook wants that. */
        val client: () -> List<String>?,
    )

    enum class Screen { OPENING, UNREAD, CAMERA, PREVIEW }

    sealed interface Clip {
        data object Making : Clip
        data object Failed : Clip
        /** A file on this phone, or one that's uploaded already. */
        data class Ready(val file: File?, val url: String? = null) : Clip
    }

    /** Sent last time, and a relay turned out to have it. */
    data class Live(val event: NostrEvent, val everywhere: Boolean)

    var screen by mutableStateOf(Screen.OPENING)
        private set
    var clip by mutableStateOf<Clip>(Clip.Making)
        private set
    /** Making the clip is taking a while. */
    var isSlow by mutableStateOf(false)
        private set
    var isPhoneFull by mutableStateOf(false)
        private set
    /** The first of two taps on "Delete last shot". */
    var isDeleting by mutableStateOf(false)
        private set
    var camera by mutableStateOf<BiteCamera?>(null)
        private set
    /** Saved shots were found that can't be read. The others are in here as well. */
    private var found by mutableStateOf<BiteShots?>(null)
    var draft by mutableStateOf(BiteDraft())
        private set
    /** A chosen video is being looked at. */
    var isChecking by mutableStateOf(false)
        private set
    /** Why the video that was chosen last can't be used. */
    var problem by mutableStateOf<BiteUpload.Problem?>(null)
        private set
    /** The phone wouldn't store the last change. It's still here until this is closed. */
    var isUnsaved by mutableStateOf(false)
        private set
    var isPosted by mutableStateOf(false)
        private set
    var live by mutableStateOf<Live?>(null)
        private set
    /** The chosen video in the folder, which can't be watched. */
    private var chosen by mutableStateOf<File?>(null)

    private var work: Job? = null
    private var question: Job? = null
    private var looking: Job? = null
    private var isClosed = false

    val shots: List<BiteShots.Shot> get() = camera?.shots?.shots.orEmpty()
    /** Without shots, a chosen or uploaded video will do. */
    val canGoOn: Boolean
        get() {
            val camera = camera ?: return false
            if (camera.isRecording || isChecking) return false
            return if (shots.isEmpty()) kept != null else camera.shots.isLongEnough
        }
    val canRecord: Boolean get() = !isPhoneFull && !isChecking && camera?.canRecord == true
    /** Shots are put away first, one by one, so that none is lost by accident. */
    val canChoose: Boolean get() = camera?.isRecording == false && !isChecking && shots.isEmpty()
    /** Worth asking about before it's closed. */
    val hasSomething: Boolean get() = shots.isNotEmpty() || kept != null || !draft.isBlank
    /** The video when there are no shots: chosen, or already uploaded. */
    private val kept: Clip.Ready? get() = chosen?.let { Clip.Ready(it) } ?: draft.video?.let { Clip.Ready(null, it.url) }
    /** False when the whole folder can't be read: then there's nothing to choose from. */
    val canDiscardUnread: Boolean get() = found != null
    val button: BitePress.Button
        get() = when {
            camera?.isRecording == true && camera?.isSaving == false -> BitePress.Button.RECORDING
            canRecord -> BitePress.Button.READY
            else -> BitePress.Button.WAITING
        }

    /** Finds the shots of last time. The camera itself is turned on by the camera screen. */
    suspend fun open() {
        if (camera != null) return
        screen = Screen.OPENING
        found = null
        val shots = try {
            withContext(Dispatchers.IO) { BiteShots.open(folder, parts.length) }
        } catch (_: IOException) {
            if (!isClosed) screen = Screen.UNREAD
            return
        }
        if (isClosed || camera != null) return
        if (shots.unreadable.isEmpty()) use(shots)
        else {
            found = shots
            screen = Screen.UNREAD
        }
    }

    /** Only the ones that can't be read go. False when the phone wouldn't delete them. */
    fun discardUnread(): Boolean {
        val shots = found ?: return true
        try {
            // What was uploaded had the discarded ones in it. That goes first, or it could still be posted.
            val saved = BiteDraft.load(folder)
            if (shots.shots.isNotEmpty() && saved?.video != null) saved.copy(video = null).save(folder)
            shots.deleteUnreadable()
        } catch (_: IOException) {
            return false
        }
        use(shots)
        return true
    }

    private fun use(shots: BiteShots) {
        found = null
        camera = BiteCamera(shots, parts.rig(), scope, parts.length)
        draft = BiteDraft.load(folder) ?: BiteDraft()
        chosen = BiteShots.chosen(folder)
        // Ready to post: with a video that's only on this phone after its upload failed, or one
        // that's uploaded already.
        if (if (shots.shots.isEmpty()) kept != null else draft.video != null) showClip() else screen = Screen.CAMERA
        lookForLive()
    }

    /**
     * It may have been sent last time, with the answer lost or the app closed. If it was changed
     * since, the change still has to be posted over it.
     */
    private fun lookForLive() {
        val signed = draft.signed ?: return
        fun isSame() = draft.signed?.id == signed.id && BiteTemplate.isUpToDate(draft, owner, parts.client())
        if (!isSame()) return
        looking = scope.launch {
            val count = parts.find(signed)
            if (count == 0 || !isActive || isPosted || isClosed || !isSame()) return@launch
            try {
                camera?.deleteAllShots()
            } catch (_: IOException) {
            }
            live = Live(signed, everywhere = count == BiteDeletion.CONFIRM.size)
        }
    }

    // What goes with it

    fun setCaption(text: String) {
        draft = draft.copy(caption = text.firstCharacters(BiteDraft.LONGEST_CAPTION))
        save()
    }

    fun setRecipe(recipe: BiteDraft.Recipe?) {
        draft = draft.copy(recipe = recipe)
        save()
    }

    /** Nothing is written once it's posted: from there it belongs to who posts it. */
    private fun save() {
        if (isPosted || isClosed || live != null) return
        isUnsaved = try {
            if (draft.isBlank) BiteDraft.delete(folder) else draft.save(folder)
            false
        } catch (_: IOException) {
            true
        }
    }

    /**
     * Before the clip changes: what was uploaded is out of date then. False when the phone
     * wouldn't store that. The clip must stay as it is, or Post would send the old one later.
     */
    private fun dropUpload(): Boolean {
        val video = draft.video ?: return true
        draft = draft.copy(video = null)
        save()
        if (BiteDraft.load(folder)?.video == null) return true
        draft = draft.copy(video = video)
        isUnsaved = false
        isPhoneFull = true
        return false
    }

    // Choosing a video

    /** @param load gives a copy that may be deleted, or null when nothing was chosen. */
    suspend fun choose(load: suspend () -> File?) {
        if (!canChoose) return
        problem = null
        isChecking = true
        var copy: File? = null
        try {
            copy = load() ?: return
            val mime = parts.check(copy)
            val uploaded = draft.video
            if (isClosed || !dropUpload()) return
            try {
                BiteShots.setChosen(copy, isQuickTime = mime == "video/quicktime", folder)
            } catch (e: IOException) {
                draft = draft.copy(video = uploaded)
                save()
                throw e
            }
            chosen = BiteShots.chosen(folder)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // What was there before still is.
            problem = (e as? BiteUpload.Unusable)?.problem ?: BiteUpload.Problem.UNOPENED
            return
        } finally {
            isChecking = false
            // Moved by now, if it's used.
            copy?.delete()
        }
        showClip()
    }

    // Recording

    /** Before the camera asks for anything, so that a full phone is known before the first shot. */
    fun lookForRoom() {
        if (camera?.isRecording != false) return
        isPhoneFull = parts.room()?.let { it < ROOM_NEEDED } ?: false
    }

    fun startShot() {
        keepLastShot()
        lookForRoom()
        problem = null
        if (canRecord && dropUpload()) camera?.startShot()
    }

    suspend fun endShot() {
        camera?.endShot()
    }

    /** Asks first. The second tap deletes it, and a while later it's a first tap again. */
    fun deleteLastShot() {
        question?.cancel()
        if (!isDeleting) {
            isDeleting = true
            question = scope.launch {
                delay(askMs)
                isDeleting = false
            }
            return
        }
        isDeleting = false
        if (!dropUpload()) return
        try {
            camera?.deleteLastShot()
        } catch (_: IOException) {
        }
        lookForRoom()
    }

    private fun keepLastShot() {
        question?.cancel()
        isDeleting = false
    }

    // The finished clip

    fun preview() {
        if (!canGoOn || screen != Screen.CAMERA) return
        keepLastShot()
        problem = null
        showClip()
    }

    private fun showClip() {
        screen = Screen.PREVIEW
        val kept = kept
        if (shots.isEmpty() && kept != null) {
            work?.cancel()
            clip = kept
        } else {
            // The shots took its place.
            BiteShots.deleteChosen(folder)
            chosen = null
            make()
        }
    }

    /** Also for another try, after it failed. */
    fun make() {
        val shots = camera?.shots ?: return
        val before = work
        before?.cancel()
        clip = Clip.Making
        isSlow = false
        work = scope.launch {
            // The one before may still be writing the same file.
            before?.join()
            val clock = launch {
                delay(slowMs)
                isSlow = true
            }
            val made = try {
                parts.join(shots.shots, shots.finished)
                Clip.Ready(shots.finished)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Clip.Failed
            } finally {
                clock.cancel()
            }
            if (isActive) clip = made
        }
    }

    /** Every shot is still there. */
    fun back() {
        if (screen != Screen.PREVIEW) return
        work?.cancel()
        clip = Clip.Making
        screen = Screen.CAMERA
    }

    /** @param start whether it's being posted now. Another tap does nothing. */
    fun post(start: (BiteDraft, File?) -> Boolean): Boolean {
        val video = clip as? Clip.Ready ?: return false
        if (screen != Screen.PREVIEW || isPosted || live != null) return false
        isPosted = start(draft, video.file)
        if (isPosted) looking?.cancel()
        return isPosted
    }

    // Leaving

    /** Turns the camera and the microphone off. The shots stay. False when it was closed before. */
    suspend fun close(): Boolean {
        if (isClosed) return false
        isClosed = true
        question?.cancel()
        looking?.cancel()
        work?.cancel()
        val camera = camera ?: return true
        camera.stop()
        // The account and its folder may be gone by now.
        if (camera.shots.hasLeftover) camera.clearLeftover()
        return true
    }

    /** False when the phone wouldn't delete them. */
    suspend fun discard(): Boolean {
        camera?.endShot()
        work?.cancel()
        // It may be writing a file in the same folder.
        work?.join()
        try {
            camera?.deleteAllShots()
        } catch (_: IOException) {
            return false
        }
        chosen = null
        draft = BiteDraft()
        return true
    }

    companion object {
        /** 15 seconds of shots and the finished clip come to about 30 MB. The phone needs some as well. */
        const val ROOM_NEEDED = 100_000_000L
    }
}

/**
 * The record button: hold to record and let go to end the shot, or tap to record hands-free
 * and tap again to end it. Times are in milliseconds.
 */
class BitePress {
    enum class Act { START, END }
    enum class Button {
        READY, RECORDING,
        /** Such as while the last shot is being saved. */
        WAITING,
    }

    /** The finger is down since then, unless it only ended a shot. */
    private var since: Long? = null
    private var started = false
    private var isDown = false

    fun down(now: Long, button: Button): Act? {
        if (isDown) return null
        isDown = true
        if (button == Button.RECORDING) return Act.END
        since = now
        started = button == Button.READY
        return if (started) Act.START else null
    }

    /** The button can be used again. A finger that was waiting for that starts the shot. */
    fun ready(): Act? {
        if (since == null || started) return null
        started = true
        return Act.START
    }

    fun up(now: Long): Act? {
        isDown = false
        val start = since ?: return null
        since = null
        return if (!started || now - start < TAP_MS) null else Act.END
    }

    /** The system took the touch away, for a call or a swipe from the edge. */
    fun lost(): Act? {
        isDown = false
        if (since == null) return null
        since = null
        return if (started) Act.END else null
    }

    companion object {
        /** Let go sooner than this, it was a tap. */
        const val TAP_MS = 300L
    }
}
