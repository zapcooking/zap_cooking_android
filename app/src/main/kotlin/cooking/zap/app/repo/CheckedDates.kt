package cooking.zap.app.repo

import android.content.SharedPreferences

/** What became of a saved list that isn't used any more. */
enum class SetAside {
    /** It couldn't be kept, so nothing was changed. */
    FAILED,
    /** There was nothing in it. */
    EMPTY,
    KEPT,
}

/**
 * Lists that were saved for an account before version 1.10.2 and aren't used any more. In a file
 * of its own, because some lists' files are emptied when the member switches accounts. The app
 * never deletes these.
 */
object SetAsideFile {
    fun name(pubkeyHex: String?): String =
        if (pubkeyHex != null) "wisp_set_aside_$pubkeyHex" else "wisp_set_aside"

    /** Keep [values] next to what's there already. False when they couldn't be written. */
    fun keep(file: SharedPreferences, values: Map<String, Any?>): Boolean {
        val there = file.all
        val editor = file.edit()
        for ((key, value) in values) {
            if (value == null) continue
            var name = key
            var n = 1
            while (name in there && there[name] != value) name = "$key ${++n}"
            when (value) {
                is String -> editor.putString(name, value)
                is Long -> editor.putLong(name, value)
                is Set<*> -> editor.putStringSet(name, value.filterIsInstance<String>().toMutableSet())
            }
        }
        return editor.commit()
    }

    /** What the member wasn't told about yet: kinds of lists, [SOME_BLOCKS] or [SOME_ROOMS]. */
    private const val NOT_TOLD = "not_told"
    /** Only a part of the saved blocks was set aside, because the account has its own list. */
    const val SOME_BLOCKS = "some_blocks"
    /** The same for chat rooms. */
    const val SOME_ROOMS = "some_rooms"

    fun notTold(file: SharedPreferences): Set<String> = file.getStringSet(NOT_TOLD, null)?.toSet().orEmpty()

    /** Several lists are read at the same time, so one at a time here. */
    @Synchronized fun tellLater(file: SharedPreferences, what: String): Boolean =
        file.edit().putStringSet(NOT_TOLD, (notTold(file) + what).toMutableSet()).commit()

    /** Only what the member saw: something else may have been added in the meantime. */
    @Synchronized fun told(file: SharedPreferences, what: Set<String>) =
        file.edit().putStringSet(NOT_TOLD, (notTold(file) - what).toMutableSet()).apply()
}

/**
 * The date of a saved copy of one of the member's own events, and whether that copy came from
 * an event whose kind, author and signature were checked. Copies saved by app versions before
 * 1.10.2 don't count as checked: [OwnLists] reads those again.
 *
 * @param contentKeys where the copy itself is saved, in the same file.
 * @param aside the same account's [SetAsideFile].
 */
class CheckedDate(
    private val prefs: () -> SharedPreferences,
    private val dateKey: String,
    private val contentKeys: List<String>,
    private val aside: () -> SharedPreferences,
) {
    /** Versions before 1.10.2 used "_checked", which doesn't count any more. */
    private val checkedKey = "${dateKey}_checked_2"
    /** This version saved the copy, or made sure of it. */
    private val sinceKey = "${dateKey}_since_2"

    private val hasContent get() = contentKeys.any(prefs()::contains)

    /** The copy was saved by a version before 1.10.2, and wasn't read again yet. */
    val isOld: Boolean get() = hasContent && !prefs().contains(sinceKey)

    /** Date of the saved copy. 0 when it isn't known, null when nothing is saved. */
    val savedAt: Long? get() = if (hasContent) prefs().getLong(dateKey, 0) else null

    /** The saved copy was checked, or relays confirmed there is none. */
    val isChecked: Boolean
        get() = prefs().run { contains(checkedKey) && getLong(checkedKey, 0) == getLong(dateKey, 0) }

    /** The saved copy was checked itself. Not so when relays only confirmed there is no such event. */
    val isFromEvent: Boolean get() = isChecked && prefs().getLong(dateKey, 0) > 0

    /**
     * Whether a checked event with this date replaces the saved copy.
     *
     * @param certain it comes from [OwnLists], which made sure it's the newest. Any other
     *   event may be an old one, so it never replaces an unchecked copy with a later date.
     */
    fun accepts(createdAt: Long, certain: Boolean): Boolean {
        val saved = savedAt ?: return true
        return when {
            isChecked -> createdAt > saved
            certain -> true
            else -> saved > 0 && createdAt >= saved
        }
    }

    /** The copy has to be read again before it's used for a change. */
    fun forgetCheck() = prefs().edit().remove(checkedKey).apply()

    /** To save together with the new content. An unchecked copy is kept once; the app never uses it again. */
    fun save(editor: SharedPreferences.Editor, createdAt: Long): SharedPreferences.Editor {
        if (isOld) keepAside()
        return editor.putLong(dateKey, createdAt).putLong(checkedKey, createdAt).putBoolean(sinceKey, true)
    }

    /** To save together with content that isn't from an event, so a first copy counts as this version's. */
    fun note(editor: SharedPreferences.Editor): SharedPreferences.Editor =
        if (isOld) editor else editor.putBoolean(sinceKey, true)

    /** To save together with what stays after the rest was set aside: no event has it. */
    fun checkedWithoutDate(editor: SharedPreferences.Editor): SharedPreferences.Editor =
        editor.putLong(dateKey, 0).putLong(checkedKey, 0).putBoolean(sinceKey, true)

    /** Not checked after all: its private part couldn't be read. */
    fun uncheck(editor: SharedPreferences.Editor): SharedPreferences.Editor = editor.remove(checkedKey)

    /** Relays confirmed there is no such event. What's saved stays, with no date. */
    fun confirmNone() {
        if (isOld) keepAside()
        prefs().edit().putLong(dateKey, 0).putLong(checkedKey, 0).putBoolean(sinceKey, true).apply()
    }

    /**
     * Move the copy to the [SetAsideFile], as if nothing was ever saved here.
     * @param more other keys with parts of it. @return false when it couldn't be kept: then it stays.
     */
    fun setAside(more: List<String> = emptyList()): Boolean {
        if (!keepAside(more)) return false
        val editor = prefs().edit()
        for (key in contentKeys + more + listOf(dateKey, checkedKey, sinceKey)) editor.remove(key)
        editor.apply()
        return true
    }

    /** Written before anything is removed, so closing the app in between loses nothing. */
    fun keepAside(more: List<String> = emptyList()): Boolean =
        SetAsideFile.keep(aside(), prefs().all.filterKeys { it in contentKeys || it in more || it == dateKey })
}

/** [CheckedDate] for lists a member has many of, each with its own name ([key]) and date. */
class CheckedSets(
    private val prefs: () -> SharedPreferences,
    marksKey: String,
    /** The lists, and what else is saved of them. */
    private val contentKeys: List<String>,
    private val aside: () -> SharedPreferences,
) {
    /** Versions before 1.10.2 saved their marks without the "_2", and those don't count any more. */
    private val prefsKey = "${marksKey}_2"
    private val checked = HashMap<String, Long>()

    @Synchronized fun isChecked(key: String, createdAt: Long): Boolean = checked[key] == createdAt

    fun accepts(key: String, savedAt: Long?, createdAt: Long, certain: Boolean): Boolean = when {
        savedAt == null -> true
        isChecked(key, savedAt) -> createdAt > savedAt
        certain -> true
        else -> savedAt > 0 && createdAt >= savedAt
    }

    @Synchronized fun mark(key: String, createdAt: Long) {
        checked[key] = createdAt
    }

    @Synchronized fun unmark(key: String) {
        checked.remove(key)
    }

    /** For another account's file. */
    @Synchronized fun load() {
        checked.clear()
        for (mark in prefs().getStringSet(prefsKey, null).orEmpty()) {
            val (at, key) = mark.split(' ', limit = 2).takeIf { it.size == 2 } ?: continue
            checked[key] = at.toLongOrNull() ?: continue
        }
    }

    /** To save together with the lists, given the date of each one. */
    @Synchronized fun save(editor: SharedPreferences.Editor, dates: Map<String, Long>): SharedPreferences.Editor {
        val prefs = prefs()
        // What an earlier version saved is kept once. The app never uses it again.
        if (!prefs.contains(prefsKey)) SetAsideFile.keep(aside(), prefs.all.filterKeys { it in contentKeys })
        val marks = dates.filter { (key, at) -> checked[key] == at }.map { (key, at) -> "$at $key" }
        return editor.putStringSet(prefsKey, marks.toMutableSet())
    }
}
