package cooking.zap.app.bites

import androidx.camera.core.Preview
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** The phone's side of [BiteCamera]. Main thread only. */
interface BiteRig {
    /** Set by the camera: whether another app has it, or no longer does. */
    var onTaken: (Boolean) -> Unit
    /** The microphone is recorded too. */
    val hasSound: Boolean
    /** Seconds since the shot began. */
    val recorded: Double

    /** Where the picture is shown. */
    fun showOn(screen: Preview.SurfaceProvider?)

    /** Which side it's looking from: the other one when the phone doesn't have [back]. Null when nothing works. */
    suspend fun start(back: Boolean, sound: Boolean): Boolean?

    /** False when the camera in use stays. */
    suspend fun use(back: Boolean): Boolean
    fun stop()

    /** Returns when the shot is over. What was saved is in the file. */
    suspend fun record(to: File, longest: Double)
    fun end()
}

/**
 * The camera behind a Bite: records shots, flips between them, and keeps each one in [BiteShots]
 * as soon as it ends, whatever ended it: a tap, the time limit, a call, or the lock button.
 *
 * @param scope on the main thread, and there until the last shot is kept.
 * @param length how many seconds a file lasts, or null when it can't be played.
 */
class BiteCamera(
    val shots: BiteShots,
    private val rig: BiteRig,
    private val scope: CoroutineScope,
    private val length: (File) -> Double?,
) {
    enum class State {
        OFF, STARTING, READY,
        /** Not allowed in Settings. */
        REFUSED,
        /** Another app has it. */
        TAKEN,
        /** No camera that works here. */
        MISSING,
    }

    var state by mutableStateOf(State.OFF)
        private set
    /** Without the microphone, shots have no sound. */
    var hasSound by mutableStateOf(false)
        private set
    private var isBack = true
    /** Until the shot is saved, which takes a moment after it was told to end. */
    var isRecording by mutableStateOf(false)
        private set
    /** The shot was told to end and isn't saved yet. */
    var isSaving by mutableStateOf(false)
        private set
    /** Seconds since the shot began. */
    var recorded by mutableDoubleStateOf(0.0)
        private set
    /** The last shot saved nothing. Cleared when the next one starts. */
    var lostShot by mutableStateOf(false)
        private set
    private var isTurning by mutableStateOf(false)

    val canRecord: Boolean get() = state == State.READY && !isRecording && !isTurning && !shots.isFull
    val canFlip: Boolean get() = state == State.READY && !isRecording && !isTurning

    /** Closed, or a new start: answers to an older one don't count. */
    private var turn = 0
    private var work: Job? = null

    init {
        rig.onTaken = { taken ->
            if (taken && state == State.READY) {
                state = State.TAKEN
                scope.launch { endShot() }
            } else if (!taken && state == State.TAKEN) {
                state = State.READY
            }
        }
    }

    fun showOn(screen: Preview.SurfaceProvider?) = rig.showOn(screen)

    /** Turns them on. Whether the app may use the camera and the microphone was asked before. */
    suspend fun start(mayLook: Boolean, mayListen: Boolean) {
        if (state == State.STARTING || state == State.READY) return
        val mine = ++turn
        if (!mayLook) {
            state = State.REFUSED
            return
        }
        state = State.STARTING
        val side = rig.start(isBack, mayListen)
        if (mine != turn) {
            if (state == State.OFF) rig.stop()
            return
        }
        if (side != null) isBack = side
        hasSound = side != null && rig.hasSound
        state = if (side == null) State.MISSING else State.READY
    }

    /** Off at once, the microphone too. A shot in progress ends first and is kept. */
    suspend fun stop() {
        turn++
        state = State.OFF
        endShot()
        if (state == State.OFF) rig.stop()
    }

    suspend fun flip() {
        if (!canFlip) return
        isTurning = true
        try {
            if (rig.use(!isBack)) isBack = !isBack
        } finally {
            isTurning = false
        }
    }

    fun startShot() {
        if (!canRecord) return
        isRecording = true
        lostShot = false
        recorded = 0.0
        val left = shots.left
        val clock = scope.launch {
            while (true) {
                delay(50)
                recorded = minOf(left, rig.recorded)
            }
        }
        work = scope.launch {
            // One that couldn't be kept before gets another try, and is never recorded over.
            if (clearLeftover() && !isSaving && shots.left > 0) rig.record(shots.inProgress, shots.left)
            val seconds = read(shots.inProgress)
            clock.cancel()
            isRecording = false
            isSaving = false
            recorded = 0.0
            lostShot = try {
                if (seconds == null || seconds <= 0) true else false.also { shots.keep(seconds) }
            } catch (_: IOException) {
                true
            }
        }
    }

    /** Returns once the shot is kept. */
    suspend fun endShot() {
        if (!isRecording) return
        isSaving = true
        rig.end()
        work?.join()
    }

    fun deleteLastShot() {
        if (!isRecording) shots.deleteLast()
    }

    fun deleteAllShots() {
        if (!isRecording) shots.deleteAll()
    }

    /**
     * A shot that couldn't be kept gets another try before the next shot, and on leaving. Otherwise
     * it would be there next time as a Bite that can't be opened. False when it's still in the way.
     */
    suspend fun clearLeftover(): Boolean = try {
        shots.clear(read(shots.inProgress))
        true
    } catch (_: IOException) {
        false
    }

    private suspend fun read(file: File): Double? = withContext(Dispatchers.IO) { if (file.exists()) length(file) else null }
}
