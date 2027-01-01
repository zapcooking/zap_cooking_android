package cooking.zap.app.repo

import android.app.Application
import android.content.SharedPreferences
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.viewmodel.PhoneStorage

/**
 * The app's own record of what was deleted, read from and written to [storage], so it's still
 * there after a restart: make another one with the same storage.
 */
internal fun deletedEventsForTest(
    storage: PhoneStorage = PhoneStorage(),
    pubkey: String? = null,
    ownAccounts: () -> Set<String> = { emptySet() },
    isFollowed: (String) -> Boolean = { false },
) = DeletedEventsRepository(
    object : Application() {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = storage.file(name)
        override fun getFilesDir() = storage.filesDir
    },
    pubkey, ownAccounts = ownAccounts, isFollowed = isFollowed,
)

/** These posts were saved as deleted by an earlier version, which didn't save who asked, and by this one. */
internal fun PhoneStorage.savedAsDeleted(vararg events: NostrEvent) {
    savedByEarlierVersion(null, *events)
    val deleted = deletedEventsForTest(this)
    events.forEach { deleted.markDeleted(listOf(it.id), it.pubkey) }
}

internal fun PhoneStorage.savedByEarlierVersion(pubkey: String?, vararg events: NostrEvent) {
    file(if (pubkey == null) "wisp_deleted_events" else "wisp_deleted_events_$pubkey")
        .values["deleted_event_ids"] = events.map { it.id }.toSet()
}
