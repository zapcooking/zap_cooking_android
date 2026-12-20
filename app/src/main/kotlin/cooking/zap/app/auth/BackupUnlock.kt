package cooking.zap.app.auth

import kotlinx.coroutines.CancellationException

/**
 * What one PIN did across every backup in the person's Drive.
 *
 * "Didn't load" and "loaded but didn't open" stay apart, because only the
 * second says anything about the PIN.
 */
data class BackupUnlockResult<T>(
    val opened: List<T>,
    val notOpened: Int,
    val notLoaded: Int
) {
    /** Why there is nothing to show, or null when at least one backup opened. */
    val problem: BackupPinProblem?
        get() = when {
            opened.isNotEmpty() -> null
            notLoaded == 0 -> BackupPinProblem.DidNotOpen
            notOpened == 0 -> BackupPinProblem.NoneLoaded
            else -> BackupPinProblem.SomeNotLoaded
        }

    /** Some accounts can be shown, but another one may be missing. */
    val someMissing: Boolean get() = opened.isNotEmpty() && notLoaded > 0
}

enum class BackupPinProblem {
    /** Every backup loaded and none opened. The only case that blames the PIN. */
    DidNotOpen,

    /** No backup loaded, so the PIN was never checked. */
    NoneLoaded,

    /** Some loaded and didn't open, others didn't load. The PIN may be right. */
    SomeNotLoaded
}

/**
 * Downloads each backup and tries to open it.
 *
 * When Google access itself is gone, the remaining backups count as not loaded
 * without being tried, so someone who declines Google's prompt isn't asked
 * again for every backup.
 */
suspend fun <T> tryBackups(
    fileIds: List<String>,
    load: suspend (fileId: String) -> String,
    open: suspend (fileId: String, payload: String) -> T
): BackupUnlockResult<T> {
    val opened = mutableListOf<T>()
    var notOpened = 0
    var notLoaded = 0
    for ((index, fileId) in fileIds.withIndex()) {
        val payload = try {
            load(fileId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is GoogleSignInException || e is DriveAuthorizationExpiredException) {
                notLoaded += fileIds.size - index
                break
            }
            notLoaded++
            continue
        }
        try {
            opened += open(fileId, payload)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            notOpened++
        }
    }
    return BackupUnlockResult(opened, notOpened, notLoaded)
}
