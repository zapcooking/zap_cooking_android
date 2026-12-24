package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.mealplan.MealPlanFetchResult
import cooking.zap.app.mealplan.MealPlanGeneration
import cooking.zap.app.mealplan.PlanCombine
import cooking.zap.app.mealplan.PlannerLogic
import cooking.zap.app.mealplan.PlannerMutations
import cooking.zap.app.mealplan.PlannerWeekState
import cooking.zap.app.mealplan.Schema
import cooking.zap.app.mealplan.Week
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.AskedAbout
import cooking.zap.app.repo.ListVersion
import cooking.zap.app.repo.PlannerRepository
import cooking.zap.app.repo.PlannerRepository.Found
import cooking.zap.app.repo.PlannerRepository.NotSaved
import cooking.zap.app.repo.PlannerRepository.WriteResult
import cooking.zap.app.repo.SentPlan
import cooking.zap.app.repo.UnsentPlan
import cooking.zap.app.repo.UnsentPlans
import cooking.zap.app.repo.version
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject

/**
 * Meal planner store — Android port of web `plannerStore.ts`. Behaviors are
 * pinned by that file's tests: neighborhood batch fetch, no-refetch of loaded
 * weeks, 2000ms per-week debounced publish (job-cancel), mutation rejection on
 * unloaded / DecryptFailed / readOnly (overwrite guard), dirty-week guard on
 * prefetch, logout clears timers + state. Refresh differs from web: it looks for a newer
 * version before it saves anything.
 *
 * Sealed week states ([PlannerWeekState]) are the investigation's new-pattern
 * flag — Loading | LoadFailed | Empty | Loaded(plan, readOnly) | DecryptFailed.
 *
 * A save replaces the whole week, so a week that didn't load can't be changed, and every save
 * first asks relays for a newer version. The cook's changes go on top of it ([PlanCombine]).
 * They only choose where both sides changed the same meal or note ([newerVersions]).
 *
 * A change is saved once a relay says it has it, and not before. Until then it stays on
 * screen whatever a load brings, waits on the phone ([PlannerRepository.keepUnsent]), and is
 * tried again when relays connect or the app opens. [unsaved] says why it isn't saved.
 *
 * Nothing started for one account is applied to the next ([generation]).
 */
class PlannerViewModel : ViewModel() {

    companion object {
        const val SAVE_DEBOUNCE_MS = 2_000L
        private const val REFRESH_HOLD_MS = 20_000L
        /** Enough to know one when it comes back. Each is kept on the phone while there are unsent changes. */
        private const val SENT_KEPT = 10
        /** After this, a tap on Retry signs the week again: a relay may not want one that old. */
        private const val SIGNED_KEPT_SECONDS = 600
    }

    private val _weeks = MutableStateFlow<Map<String, PlannerWeekState>>(emptyMap())
    val weeks: StateFlow<Map<String, PlannerWeekState>> = _weeks.asStateFlow()

    private val _staleWeeks = MutableStateFlow<Set<String>>(emptySet())
    /** Weeks on screen whose last load didn't reach enough relays, so they may be out of date. */
    val staleWeeks: StateFlow<Set<String>> = _staleWeeks.asStateFlow()

    /** The cook's changes to a week can't go on top of a newer version without them. */
    data class NewerVersion(
        /** The week as each choice would leave it. [mine] is null when it can't be chosen. */
        val mine: Schema.MealPlan? = null,
        /** Null when it couldn't be unlocked. */
        val other: Schema.MealPlan? = null,
        /** What was changed on both sides. Empty when the newer one can't be changed here at all. */
        val conflicts: List<PlanCombine.Spot> = emptyList(),
    ) {
        val locked: Boolean get() = other == null
        /** Never over one they can't see, or one from a newer app. */
        val canKeepMine: Boolean get() = mine != null
    }

    private val _newerVersions = MutableStateFlow<Map<String, NewerVersion>>(emptyMap())
    /** Weeks that can't be saved or changed until the cook chooses: [keepMine] or [useOther]. */
    val newerVersions: StateFlow<Map<String, NewerVersion>> = _newerVersions.asStateFlow()

    private val _unsaved = MutableStateFlow<Map<String, NotSaved>>(emptyMap())
    /** Weeks whose last save failed, so their changes are only here. Not those in [newerVersions]. */
    val unsaved: StateFlow<Map<String, NotSaved>> = _unsaved.asStateFlow()

    private val _savingWeeks = MutableStateFlow<Set<String>>(emptySet())
    val savingWeeks: StateFlow<Set<String>> = _savingWeeks.asStateFlow()

    private val _signingAgain = MutableStateFlow<Set<String>>(emptySet())
    /** Weeks that changed during a save, so the signer is asking about it again. */
    val signingAgain: StateFlow<Set<String>> = _signingAgain.asStateFlow()

    private val _refreshingWeeks = MutableStateFlow<Set<String>>(emptySet())
    /** Weeks on screen being loaded again. They can't be changed until that finishes. */
    val refreshingWeeks: StateFlow<Set<String>> = _refreshingWeeks.asStateFlow()

    /** The week the planner is showing right now, if it's open. A pop-up about it would say it twice. */
    @Volatile var weekOnScreen: String? = null

    private val _currentWeekId = MutableStateFlow(Week.currentWeekId())
    val currentWeekId: StateFlow<String> = _currentWeekId.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _initialized = MutableStateFlow(false)
    val initialized: StateFlow<Boolean> = _initialized.asStateFlow()

    private val _saving = MutableStateFlow(false)
    val saving: StateFlow<Boolean> = _saving.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _lastSaved = MutableStateFlow<Long?>(null)
    val lastSaved: StateFlow<Long?> = _lastSaved.asStateFlow()

    private val _canWrite = MutableStateFlow(false)
    val canWrite: StateFlow<Boolean> = _canWrite.asStateFlow()

    private var repo: PlannerRepository? = null
    private var canWriteProvider: () -> Boolean = { false }
    /** The one [watching] listens to. */
    private var watched: PlannerRepository? = null
    /** Last [bind] account key — identity change clears timers + sealed weeks. */
    private var boundAccountKey: String? = null
    /** Last [bind] write capability — READ_ONLY→signing must refetch/decrypt. */
    private var boundCanWrite: Boolean? = null
    private var hasBoundIdentity = false
    private var boundVisit: String? = null
    private var reloadOnLoad = false
    private var watching: Job? = null

    /** A signer may never answer, so a refresh stops edits for this long at most. */
    internal var refreshHoldMs = REFRESH_HOLD_MS

    /**
     * Waits before sending again when no relay answered or took a save. Relays can be connected
     * and still too slow, and then no reconnect sets off the next try.
     */
    internal var resendMs = listOf(5_000L, 15_000L, 30_000L, 60_000L, 120_000L)

    private var loadJob: Job? = null
    private val saveJobs = HashMap<String, Job>()
    private val loadMutex = Mutex()

    /** [both] goes on top of [newer]. [aboutEarlier]: it's between the cook's own changes, see [UnsentPlan.earlier]. */
    private class Choice(val newer: Found.Newer, val both: PlanCombine.Combined, val aboutEarlier: Boolean = false)

    /** A save that's signed, made of the week as it was after [edit]. */
    private class Signed(val event: NostrEvent, val plan: Schema.MealPlan, val edit: Int)

    /** What's known about one week, besides what's on screen. Guarded by [lock]. */
    private class WeekRecord {
        /** Edits made here, and how many of them relays have. */
        var edits = 0
        var savedEdits = 0
        /** The version the week on screen is built on, and what it held. The cook's changes are the difference. */
        var shown = ListVersion.NONE
        var base: Schema.MealPlan? = null
        /** Saves sent since then. One can reach a relay even when it looked like it failed. */
        var sent = emptyList<SentPlan>()
        /** Left here by an older version of the app, which didn't know whether a relay had it. */
        var unchecked: Schema.MealPlan? = null
        /** See [UnsentPlan.earlier]. */
        var earlier: UnsentPlan? = null
        /** What the cook has to choose about. */
        var choice: Choice? = null
        /** [choice] is from before the app closed, and hasn't been compared with relays since. */
        var recheck = false
        /** The last save signed. Sent again as it is while the week stays the same, so the signer isn't asked again. */
        var signed: Signed? = null
        /** The next of [resendMs]. */
        var resend: Job? = null
        /** The cook tapped Retry: passed to the next save. */
        var tapped = false
        /** The signer said no, so it isn't asked again until the cook does something. */
        var refused = false
        var saving = false
        /** One save or delete at a time; the next one waits, then saves the latest plan. */
        val writing = Mutex()

        /** An edit that no finished save included. */
        val dirty get() = edits > savedEdits
    }

    /** Guards the week map together with everything below. Never held while suspended. */
    private val lock = Any()
    private val records = HashMap<String, WeekRecord>()
    /** This account's unsent changes have been read from the phone. */
    private var restored = false
    private val restoring = Mutex()
    /** See [cooking.zap.app.repo.UnsentPlans.unchecked]. */
    private var unchecked = emptySet<String>()
    /** Goes up in [clear], so work for the last account is dropped. */
    private var generation = 0

    /**
     * How many times [scheduleSave] has been invoked on this instance.
     * Load-bearing for Cheffy apply: seven meals must increment this once,
     * not seven times. Debounce coalescing would hide a loop of [setSlot]
     * if tests only counted saves after 2s.
     */
    internal var scheduledSaveCount: Int = 0
        private set

    val writeResults: SharedFlow<PlannerRepository.WriteResult>
        get() = requireNotNull(repo).writeResults

    /**
     * Bind the active [PlannerRepository]. Pass [accountKey] (active pubkey or
     * null when logged out) so logout / account switch clears state without
     * wiping on every Recipes-tab re-entry. What's unsaved stays on the phone for
     * that account, and is sent when it's bound again. Write-capability flips (e.g.
     * READ_ONLY → signing) also clear so [load] refetches instead of treating
     * prior Empty/Loaded weeks as already loaded.
     *
     * This outlives the planner screen, so that leaving it can't drop changes that aren't
     * saved. A new [visit] loads every other week again; null when it isn't for the screen.
     */
    fun bind(
        repo: PlannerRepository,
        canWriteProvider: () -> Boolean,
        accountKey: String? = null,
        visit: String? = null,
    ) {
        val canWriteNow = canWriteProvider()
        val identityChanged = hasBoundIdentity &&
            (boundAccountKey != accountKey || boundCanWrite != canWriteNow)
        if (identityChanged) {
            clear()
        }
        if (visit != null && visit != boundVisit) {
            boundVisit = visit
            startVisit()
        }
        val isNew = !hasBoundIdentity || identityChanged
        hasBoundIdentity = true
        synchronized(lock) {
            boundAccountKey = accountKey
            this.repo = repo
        }
        boundCanWrite = canWriteNow
        this.canWriteProvider = canWriteProvider
        _canWrite.value = canWriteNow
        if (repo !== watched) {
            watched = repo
            watching?.cancel()
            watching = viewModelScope.launch(Dispatchers.Default) { repo.reconnected().collect { sendUnsaved() } }
        }
        // From before the app was last closed, or this account last signed out.
        if (isNew && canWriteNow) viewModelScope.launch(Dispatchers.Default) { sendUnsaved() }
    }

    private fun startVisit() = synchronized(lock) {
        if (_weeks.value.isEmpty()) return@synchronized
        _weeks.value = _weeks.value.filterKeys(::hasUnsavedEdit)
        _staleWeeks.value = _staleWeeks.value.filterTo(HashSet()) { it in _weeks.value }
        if (_currentWeekId.value !in _weeks.value) _currentWeekId.value = Week.currentWeekId()
        reloadOnLoad = true
    }

    // ---- navigation / load --------------------------------------------------

    /** Load current week + neighbors (one multi-#d fetch). */
    fun load() {
        _canWrite.value = canWriteProvider()
        if (reloadOnLoad) {
            reloadOnLoad = false
            refresh()
            return
        }
        launchLoad {
            loadWeeks(PlannerLogic.neighborhood(_currentWeekId.value))
        }
    }

    /**
     * Force-refetch neighborhood. The weeks stay on screen, but can't be changed meanwhile.
     * Unsaved edits are saved afterwards, on top of any newer version.
     */
    fun refresh() = refresh(retriedWeek = null)

    /** The cook tapped Retry on a week that didn't load: also asks their signer again for it if they declined. */
    fun retry() = refresh(retriedWeek = _currentWeekId.value)

    private fun refresh(retriedWeek: String?) {
        synchronized(lock) { records.values.forEach { it.refused = false } }
        launchLoad {
            loadWeeks(
                PlannerLogic.neighborhood(retriedWeek ?: _currentWeekId.value),
                force = true,
                retriedWeek = retriedWeek,
            )
        }
    }

    fun goToWeek(weekId: String) {
        if (!Week.isValidWeekId(weekId)) return
        _currentWeekId.value = weekId
        launchLoad {
            loadWeeks(PlannerLogic.neighborhood(weekId))
        }
    }

    fun nextWeek() = goToWeek(Week.nextWeekId(_currentWeekId.value))
    fun prevWeek() = goToWeek(Week.prevWeekId(_currentWeekId.value))
    fun goToCurrentWeek() = goToWeek(Week.currentWeekId())

    private suspend fun loadWeeks(
        weekIds: List<String>,
        force: Boolean = false,
        retriedWeek: String? = null,
    ) {
        val r = repo ?: return
        // Or a load would put an older version where the cook's own changes belong.
        restore()
        loadMutex.withLock {
            val startedIn: Int
            val refreshing: Set<String>
            val targets = synchronized(lock) {
                startedIn = generation
                // A week left in Loading by a cancelled load, or one that didn't load, is tried again.
                val loaded = _weeks.value
                    .filterValues { it !is PlannerWeekState.Loading && it !is PlannerWeekState.LoadFailed }.keys
                val unsaved = if (force) emptySet() else weekIds.filterTo(HashSet(), ::hasUnsavedEdit)
                // Unsaved weeks are checked when they're saved, but not while the cook has to choose.
                val recheck = weekIds.filter { records[it]?.recheck == true }
                (PlannerLogic.fetchTargets(weekIds, loaded, unsaved, force) + recheck).distinct()
                    .onEach { id -> if (id !in loaded) putWeek(id, PlannerWeekState.Loading) }
                    .also { ids ->
                        refreshing = ids.filterTo(HashSet()) { it in loaded }
                        _refreshingWeeks.value += refreshing
                    }
            }
            if (targets.isEmpty()) {
                _initialized.value = true
                return
            }
            _loading.value = true
            val hold = viewModelScope.launch(Dispatchers.Default) {
                delay(refreshHoldMs)
                synchronized(lock) {
                    if (startedIn != generation) return@launch
                    _refreshingWeeks.value -= refreshing
                    _staleWeeks.value += refreshing
                }
            }
            try {
                var failure: String? = null
                val results = try {
                    r.fetchMealPlans(targets, retriedWeek)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e.message ?: "Failed to load meal plans"
                    targets.associateWith { MealPlanFetchResult.Unavailable(it) }
                }
                synchronized(lock) {
                    // Signed out, or switched account.
                    if (startedIn != generation) return
                    for (id in targets) applyLoaded(id, results[id])
                    _error.value = failure
                    _initialized.value = true
                }
            } finally {
                hold.cancel()
                synchronized(lock) { if (startedIn == generation) _refreshingWeeks.value -= refreshing }
                _loading.value = false
            }
        }
    }

    /** Put one loaded week on screen, unless what's there is newer. Call with [lock] held. */
    private fun applyLoaded(weekId: String, loaded: MealPlanFetchResult?) {
        val result = withoutDeleted(weekId, loaded)
        val record = recordOf(weekId)
        val event = when (result) {
            is MealPlanFetchResult.Ok -> result.event
            is MealPlanFetchResult.DecryptFailed -> result.event
            else -> null
        }
        val version = event?.version() ?: ListVersion.NONE
        if (record.dirty) {
            // The cook's changes stay, and go on top of a newer one. A save under way does that itself.
            if (result is MealPlanFetchResult.Unavailable) {
                _staleWeeks.value += weekId
                return
            }
            _staleWeeks.value -= weekId
            record.recheck = false
            if (record.saving) return
            if (isStillAsked(weekId, record, version)) return
            // Only the phone has this one, and it's a save no relay confirmed. That doesn't make it saved.
            if (result is MealPlanFetchResult.Ok && !result.onRelay && record.sent.any { it.version == version }) return
            when {
                !version.isNewerThan(record.shown) -> {
                    forgetNewer(weekId)
                    remember()
                    addEarlier(weekId, record)
                }
                result is MealPlanFetchResult.Ok ->
                    takeNewest(weekId, record, Found.Newer(result.plan, result.readOnly, version))
                else -> takeNewest(weekId, record, Found.Locked(version))
            }
            return
        }
        forgetNewer(weekId)
        val onScreen = _weeks.value[weekId]
            ?.takeIf { it !is PlannerWeekState.Loading && it !is PlannerWeekState.LoadFailed }
        if (onScreen != null) {
            // Relays didn't answer, or the same version couldn't be unlocked this time.
            if (result is MealPlanFetchResult.Unavailable ||
                (result is MealPlanFetchResult.DecryptFailed && onScreen is PlannerWeekState.Loaded && version == record.shown)
            ) {
                _staleWeeks.value += weekId
                return
            }
            // An older version, or none, after a save made here.
            if (record.shown.isNewerThan(version)) {
                _staleWeeks.value -= weekId
                return
            }
        }
        record.shown = version
        record.base = (result as? MealPlanFetchResult.Ok)?.plan
        record.sent = emptyList()
        record.unchecked = null
        if (result is MealPlanFetchResult.Ok && result.mayBeOutOfDate) _staleWeeks.value += weekId
        else _staleWeeks.value -= weekId
        putWeek(weekId, PlannerLogic.toWeekState(weekId, result))
        if (result is MealPlanFetchResult.Ok && result.event.id in unchecked) applyUnchecked(weekId, record, result)
    }

    /**
     * An older version of the app may have shown this as saved when no relay had taken it.
     * Unless one has it now, all of it counts as unsent. Call with [lock] held.
     */
    private fun applyUnchecked(weekId: String, record: WeekRecord, result: MealPlanFetchResult.Ok) {
        if (!result.onRelay && !result.readOnly) {
            record.sent = listOf(SentPlan(record.shown, result.plan))
            record.unchecked = result.plan
            record.shown = ListVersion.NONE
            record.base = null
            // Relays didn't all answer, so that isn't known yet.
            if (result.mayBeOutOfDate) return
            record.edits++
        }
        unchecked = unchecked - result.event.id
        remember()
    }

    /**
     * The cook may have deleted this plan after it was read, while the load waited for their
     * signer. Then there's no plan, as long as enough relays answered to say so.
     */
    private fun withoutDeleted(weekId: String, result: MealPlanFetchResult?): MealPlanFetchResult? {
        val event = when (result) {
            is MealPlanFetchResult.Ok -> result.event
            is MealPlanFetchResult.DecryptFailed -> result.event
            else -> null
        }
        if (event == null || repo?.isDeleted(event) != true) return result
        val confirmed = result is MealPlanFetchResult.Ok && !result.mayBeOutOfDate
        return if (confirmed) null else MealPlanFetchResult.Unavailable(weekId)
    }

    // ---- a newer version than the one the cook changed ----------------------

    private fun recordOf(weekId: String) = records.getOrPut(weekId) { WeekRecord() }

    /** Call with [lock] held. */
    private fun forgetNewer(weekId: String) {
        records[weekId]?.choice = null
        _newerVersions.value -= weekId
    }

    /** Call with [lock] held. */
    private fun isHeld(weekId: String): Boolean =
        weekId in _refreshingWeeks.value || weekId in _newerVersions.value

    /**
     * Whether what the cook is choosing about still stands, now that relays have [version].
     * Only a newer one from somewhere else, or deleting the week, takes its place. An earlier save
     * from here can turn up too, but holds none of it: that one is saved over once they've
     * chosen. Call with [lock] held.
     */
    private fun isStillAsked(weekId: String, record: WeekRecord, version: ListVersion): Boolean {
        val about = record.choice?.newer ?: return false
        return stands(weekId, about, version, record.sent + record.earlier?.sent.orEmpty())
    }

    /** See [isStillAsked]. [sent] is what was sent from here. */
    private fun stands(weekId: String, about: Found.Newer, version: ListVersion, sent: List<SentPlan>): Boolean {
        val author = boundAccountKey ?: return false
        if (!about.deleted && repo?.isDeleted(author, weekId, about.version) == true) return false
        return !version.isNewerThan(about.version) || sent.any { it.version == version }
    }

    /**
     * Take in what relays have now. False when the cook's changes can't go on top of it, and so
     * can't be saved: [unsaved] or [newerVersions] says why. Call with [lock] held.
     */
    private fun takeNewest(weekId: String, record: WeekRecord, found: Found): Boolean {
        when (found) {
            Found.Unavailable -> {
                _unsaved.value += weekId to NotSaved.UNCONFIRMED
                return false
            }
            is Found.Locked -> {
                if (isStillAsked(weekId, record, found.version)) return false
                record.choice = null
                hold(weekId, NewerVersion())
                remember()
                return false
            }
            Found.Same -> Unit
            is Found.Newer -> if (found.deleted || found.version.isNewerThan(record.shown)) {
                val mine = PlannerLogic.planOf(_weeks.value[weekId]) ?: return false
                if (isStillAsked(weekId, record, found.version)) return false
                if (found.readOnly) {
                    record.choice = null
                    hold(weekId, NewerVersion(other = found.plan))
                    remember()
                    return false
                }
                val combined = combine(weekId, record, mine, found)
                if (combined.conflicts.isNotEmpty()) {
                    ask(weekId, record, found, combined)
                    remember()
                    return false
                }
                accept(weekId, record, found, combined.mine, combined.mineChanged)
            }
        }
        forgetNewer(weekId)
        return addEarlier(weekId, record)
    }

    private fun combine(weekId: String, record: WeekRecord, mine: Schema.MealPlan, found: Found.Newer) = PlanCombine.combine(
        // What an older app left here was deleted with the rest, whether or not a relay ever had it.
        base = record.unchecked?.takeIf { found.deleted } ?: record.base ?: Schema.createEmptyMealPlan(weekId),
        mine = mine,
        newer = found.plan,
        version = found.version,
        sent = record.sent,
        shownAsSaved = record.unchecked,
    )

    /** Call with [lock] held. */
    private fun ask(weekId: String, record: WeekRecord, found: Found.Newer, combined: PlanCombine.Combined) {
        record.choice = Choice(found, combined)
        hold(weekId, NewerVersion(combined.mine, combined.newer, combined.conflicts))
    }

    /**
     * Put [WeekRecord.earlier] on top of the week on screen. False when the cook has to choose
     * first. Call with [lock] held.
     */
    private fun addEarlier(weekId: String, record: WeekRecord): Boolean {
        var earlier = record.earlier ?: return true
        val later = PlannerLogic.planOf(_weeks.value[weekId]) ?: return false
        // What the cook was choosing about when the app closed.
        val about = earlier.askedAbout?.let(::found)
        val stands = about != null && about.version != record.shown && stands(weekId, about, record.shown, earlier.sent)
        // See [tookEarlier].
        val onlyAsks = about != null && earlier.mine == earlier.base
        if (onlyAsks && !stands) {
            record.earlier = earlier.earlier
            remember()
            return addEarlier(weekId, record)
        }
        if (about != null && onlyAsks) {
            // Back to what the week was then, so that everything changed since is the cook's.
            record.edits++
            record.shown = earlier.version
            record.base = earlier.base
            record.unchecked = earlier.unchecked
            record.sent = (earlier.sent + record.sent).distinctBy { it.version }.takeLast(SENT_KEPT)
            record.earlier = earlier.earlier
            return takeNewest(weekId, record, about)
        }
        if (!stands) {
            earlier = earlier.copy(askedAbout = null)
            record.earlier = earlier
        }
        // Unsaved until these are too, even if nothing else is.
        record.edits++
        // First on what relays had, since they may have some of it already. What the cook has
        // changed since is the difference between that and the screen.
        val onRelays = record.base ?: Schema.createEmptyMealPlan(weekId)
        val left = PlanCombine.combine(
            base = earlier.base ?: Schema.createEmptyMealPlan(weekId),
            mine = earlier.mine,
            newer = onRelays,
            version = record.shown,
            sent = earlier.sent,
            shownAsSaved = earlier.unchecked,
        )
        val combined = PlanCombine.combine(base = onRelays, mine = left.mine, newer = later, ask = left.conflicts.toSet())
        if (combined.conflicts.isNotEmpty()) {
            // What's on screen is what the cook sees as theirs.
            val both = PlanCombine.Combined(combined.newer, combined.mine, combined.conflicts, mineChanged = true, newerChanged = true)
            val base = Found.Newer(onRelays, readOnly = false, record.shown)
            record.choice = Choice(base, both, aboutEarlier = true)
            hold(weekId, NewerVersion(both.mine, both.newer, both.conflicts))
            remember()
            return false
        }
        tookEarlier(record)
        putWeek(weekId, PlannerWeekState.Loaded(combined.mine, readOnly = false))
        remember()
        return addEarlier(weekId, record)
    }

    /**
     * Its changes are in the week on screen now. If the cook was choosing about something then,
     * only that question is left of it. If not, any it was itself waiting to be combined with are
     * next. Call with [lock] held.
     */
    private fun tookEarlier(record: WeekRecord) {
        val earlier = record.earlier ?: return
        val base = earlier.base ?: Schema.createEmptyMealPlan(earlier.weekId)
        record.earlier = if (earlier.askedAbout != null) earlier.copy(mine = base, base = base) else earlier.earlier
        record.sent = (earlier.sent.filter { it.version.isNewerThan(record.shown) } + record.sent).takeLast(SENT_KEPT)
    }

    private fun found(about: AskedAbout) = Found.Newer(about.plan, readOnly = false, about.version, about.deleted)

    /** Call with [lock] held. */
    private fun hold(weekId: String, newer: NewerVersion) {
        _unsaved.value -= weekId
        _signingAgain.value -= weekId
        _newerVersions.value += weekId to newer
    }

    /** The week on screen is now [plan], built on [found]. Call with [lock] held. */
    private fun accept(weekId: String, record: WeekRecord, found: Found.Newer, plan: Schema.MealPlan, changed: Boolean) {
        record.shown = found.version
        record.base = found.plan
        record.signed = null
        // Relays have dropped the older ones for this.
        record.sent = record.sent.filter { it.version.isNewerThan(found.version) }
        record.unchecked = null
        forgetNewer(weekId)
        // An unconfirmed save dated later than this would win if it's on a relay, so save over it.
        val done = !changed && record.sent.isEmpty()
        if (done) settled(weekId, record)
        putWeek(
            weekId,
            if (found.deleted && done) PlannerWeekState.Empty(plan) else PlannerWeekState.Loaded(plan, found.readOnly),
        )
        remember()
    }

    /** Everything here is saved. Call with [lock] held. */
    private fun settled(weekId: String, record: WeekRecord) {
        record.savedEdits = record.edits
        record.sent = emptyList()
        record.signed = null
        record.resend?.cancel()
        record.refused = false
        record.tapped = false
        saveJobs.remove(weekId)?.cancel()
        _unsaved.value -= weekId
        _signingAgain.value -= weekId
    }

    /** The cook chose their own version of what both sides changed. The rest of both is kept. */
    fun keepMine(weekId: String) = choose(weekId) { newer, both -> accept(weekId, recordOf(weekId), newer, both.mine, both.mineChanged) }

    /** The cook chose the other version of what both sides changed. The rest of both is kept. */
    fun useOther(weekId: String) {
        synchronized(lock) {
            val other = _newerVersions.value[weekId]?.other ?: return
            // From a newer app, so none of the cook's changes can go on it.
            val record = recordOf(weekId)
            if (record.choice == null) {
                forgetNewer(weekId)
                settled(weekId, record)
                // Read again with its version, which this doesn't have.
                record.shown = ListVersion.NONE
                record.base = null
                record.earlier = null
                putWeek(weekId, PlannerWeekState.Loaded(other, readOnly = true))
                remember()
                return
            }
        }
        choose(weekId) { newer, both -> accept(weekId, recordOf(weekId), newer, both.newer, both.newerChanged) }
    }

    private fun choose(weekId: String, then: (Found.Newer, PlanCombine.Combined) -> Unit) {
        synchronized(lock) {
            val record = records[weekId] ?: return
            val choice = record.choice ?: return
            record.refused = false
            if (choice.aboutEarlier) tookEarlier(record)
            then(choice.newer, choice.both)
        }
        viewModelScope.launch(Dispatchers.Default) { performSave(weekId) }
    }

    // ---- mutations (return false when rejected — overwrite guard) -----------

    fun setSlot(weekId: String, day: String, slot: String, entry: JsonObject): Boolean =
        mutatePlan(weekId) { PlannerMutations.setSlot(it, day, slot, entry) }

    fun clearSlot(weekId: String, day: String, slot: String): Boolean =
        mutatePlan(weekId) { PlannerMutations.clearSlot(it, day, slot) }

    fun setDayNotes(weekId: String, day: String, notes: String): Boolean =
        mutatePlan(weekId) { PlannerMutations.setDayNotes(it, day, notes) }

    fun setWeekNotes(weekId: String, notes: String): Boolean =
        mutatePlan(weekId) { PlannerMutations.setWeekNotes(it, notes) }

    /**
     * Apply an approved Cheffy plan in one [mutatePlan] / one scheduled save.
     * Fill-empty occupancy is decided inside the transform against the plan
     * mutatePlan reads from the current week map — not against a preview snapshot.
     * Returns false (and does not schedule a save) when nothing is applicable.
     */
    fun applyGeneratedPlan(
        weekId: String,
        meals: List<MealPlanGeneration.GeneratedMeal>,
        strategy: MealPlanGeneration.MealPlanStrategy =
            MealPlanGeneration.MealPlanStrategy.FILL_EMPTY,
    ): Boolean {
        if (meals.isEmpty()) return false
        return mutatePlan(weekId) { PlannerMutations.applyGeneratedPlan(it, meals, strategy) }
    }

    /** Test seam: paint a week state without a repository fetch. */
    internal fun seedWeekForTest(weekId: String, state: PlannerWeekState) {
        synchronized(lock) { putWeek(weekId, state) }
    }

    private fun mutatePlan(
        weekId: String,
        transform: (Schema.MealPlan) -> Schema.MealPlan,
    ): Boolean = synchronized(lock) {
        val state = _weeks.value[weekId]
        if (!PlannerLogic.canMutate(state) || isHeld(weekId)) return false
        val plan = PlannerLogic.planOf(state) ?: return false
        val transformed = transform(plan)
        if (transformed.json == plan.json) return false
        putWeek(weekId, PlannerLogic.afterMutation(transformed))
        val record = recordOf(weekId)
        record.edits++
        record.refused = false
        remember()
        scheduleSave(weekId)
        // The phone couldn't be read before, so this edit isn't kept there until it can.
        if (!restored) viewModelScope.launch(Dispatchers.Default) { sendUnsaved() }
        true
    }

    /**
     * Refused for a week that didn't load, or may be newer: nobody has seen what would be
     * deleted. The week stays until a relay has the deletion.
     */
    fun deleteWeek(weekId: String) {
        val startedIn: Int
        val record: WeekRecord
        synchronized(lock) {
            if (isHeld(weekId)) return
            when (_weeks.value[weekId]) {
                null, is PlannerWeekState.Loading, is PlannerWeekState.LoadFailed -> return
                else -> Unit
            }
            startedIn = generation
            record = recordOf(weekId)
            saveJobs.remove(weekId)?.cancel()
        }
        viewModelScope.launch(Dispatchers.Default) {
            // Waits for a save already under way — otherwise it could land after the
            // delete and bring the plan back on relays.
            record.writing.withLock { deleteNow(weekId, record, startedIn) }
        }
    }

    private suspend fun deleteNow(weekId: String, record: WeekRecord, startedIn: Int) {
        val r = repo ?: return
        val author: String
        val shown: ListVersion
        val edit: Int
        synchronized(lock) {
            if (startedIn != generation) return
            author = boundAccountKey ?: return
            shown = record.shown
            edit = record.edits
        }
        val signer = r.signerFor(author) ?: return r.report(WriteResult.SignerMissing(weekId))
        val found = r.check(weekId, author, shown, again = false)
        val sent = synchronized(lock) {
            if (startedIn != generation) return
            if (found != Found.Same) {
                // Show the cook what they'd be deleting, or why it isn't known.
                if (record.dirty) takeNewest(weekId, record, found)
                else if (found is Found.Newer) accept(weekId, record, found, found.plan, changed = false)
                _error.value = "Meal plan not deleted"
                return
            }
            record.sent.maxOfOrNull { it.version.at } ?: 0L
        }
        val deletedAt = try {
            r.deleteMealPlan(weekId, signer, shown, after = sent)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        synchronized(lock) {
            if (startedIn != generation) return
            if (deletedAt == null) {
                _error.value = "Meal plan not deleted"
                return
            }
            val empty = Schema.createEmptyMealPlan(weekId)
            record.shown = ListVersion(deletedAt, "")
            record.base = empty
            record.sent = emptyList()
            // One made since the cook confirmed isn't part of what they deleted.
            if (record.edits == edit) {
                settled(weekId, record)
                putWeek(weekId, PlannerWeekState.Empty(empty))
            }
            remember()
            _error.value = null
        }
    }

    // ---- debounce -----------------------------------------------------------

    /** Call with [lock] held. */
    private fun scheduleSave(weekId: String) {
        scheduledSaveCount++
        saveJobs.remove(weekId)?.cancel()
        saveJobs[weekId] = viewModelScope.launch(Dispatchers.Default) {
            delay(SAVE_DEBOUNCE_MS)
            // From here a newer edit schedules its own save, and no longer cancels this one.
            synchronized(lock) { saveJobs.remove(weekId) }
            performSave(weekId)
        }
    }

    /**
     * Saves the week's changes. Waits for a save already under way. Edits made meanwhile are
     * saved too. [resend] is how many of [resendMs] have passed.
     */
    private suspend fun performSave(weekId: String, resend: Int = 0) {
        val job = currentCoroutineContext()[Job]
        val record = synchronized(lock) { records[weekId] } ?: return
        record.writing.withLock {
            val r = repo ?: return
            val startedIn: Int
            val author: String
            val again: Boolean
            synchronized(lock) {
                // A held week is saved, or not, once the refresh or the cook has decided.
                if (records[weekId] !== record || !record.dirty || record.refused || isHeld(weekId)) return
                startedIn = generation
                author = boundAccountKey ?: return
                if (record.resend !== job) record.resend?.cancel()
                record.resend = null
                again = record.tapped
                record.tapped = false
                record.saving = true
                _savingWeeks.value += weekId
                _saving.value = true
            }
            var result: WriteResult? = null
            try {
                result = publishEdits(r, weekId, record, startedIn, author, again)
            } finally {
                synchronized(lock) {
                    record.saving = false
                    if (startedIn == generation) {
                        _savingWeeks.value -= weekId
                        if (_savingWeeks.value.isEmpty() && saveJobs.isEmpty()) _saving.value = false
                        // Never after the signer said no, and not while the cook has to choose.
                        if (record.dirty && _unsaved.value[weekId] == NotSaved.UNCONFIRMED && resend < resendMs.size) {
                            record.resend = viewModelScope.launch(Dispatchers.Default) {
                                delay(resendMs[resend])
                                performSave(weekId, resend + 1)
                            }
                        }
                    }
                }
            }
            result?.let(r::report)
        }
    }

    /** Null when there's nothing to tell the cook. */
    private suspend fun publishEdits(
        r: PlannerRepository,
        weekId: String,
        record: WeekRecord,
        startedIn: Int,
        author: String,
        again: Boolean,
    ): WriteResult? {
        /** Call with [lock] held. */
        fun gone() = startedIn != generation || records[weekId] !== record

        /** Call with [lock] held. Says so only when that's news, or they asked. */
        fun stopped(before: NotSaved?): WriteResult? {
            val why = _unsaved.value[weekId]
            return if (again || why == null || why != before) WriteResult.SaveStopped(weekId, why) else null
        }

        fun stop(why: NotSaved): WriteResult? = synchronized(lock) {
            if (gone()) return null
            val before = _unsaved.value[weekId]
            record.refused = why == NotSaved.REFUSED
            _signingAgain.value -= weekId
            _unsaved.value += weekId to why
            stopped(before)
        }

        var found: Found? = null
        var changedMeanwhile = 0
        while (true) {
            val signer = r.signerFor(author)
                ?: return if (synchronized(lock) { gone() }) null else WriteResult.AccountChanged(weekId)
            val newest = found ?: r.check(weekId, author, synchronized(lock) { record.shown }, again)
            found = null
            val edit: Int
            val plan: Schema.MealPlan
            val signed: Signed?
            synchronized(lock) {
                if (gone()) return null
                val before = _unsaved.value[weekId]
                if (!takeNewest(weekId, record, newest)) return stopped(before)
                // Everything changed here was already there.
                if (!record.dirty) return WriteResult.Ok(weekId)
                edit = record.edits
                signed = record.signed?.takeIf {
                    it.edit == edit && it.event.version().isNewerThan(record.shown) &&
                        !(again && it.event.created_at < System.currentTimeMillis() / 1000 - SIGNED_KEPT_SECONDS)
                }
                plan = signed?.plan ?: r.stamped(
                    PlannerLogic.planOf(_weeks.value[weekId]) ?: return null,
                    after = maxOf(record.shown.at, record.sent.maxOfOrNull { it.version.at } ?: 0L),
                )
            }
            val event = signed?.event ?: try {
                r.sign(signer, plan)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return stop(NotSaved.REFUSED)
            }
            // A signer can take minutes, and one may have been saved somewhere else since.
            val second = if (signed != null) Found.Same else r.check(weekId, author, synchronized(lock) { record.shown }, again)
            val publish = synchronized(lock) {
                if (gone()) return null
                _signingAgain.value -= weekId
                (second == Found.Same && !r.isBehind(weekId, record.shown)).also {
                    if (it) {
                        // Before it's sent: a relay can take it even if this is the last the app does.
                        if (signed == null) record.sent = (record.sent + SentPlan(event.version(), plan)).takeLast(SENT_KEPT)
                        record.signed = Signed(event, plan, edit)
                        remember()
                    }
                }
            }
            if (!publish) {
                // Drop what was signed and start from the newer one, but only once.
                if (second is Found.Newer || second == Found.Same) {
                    if (++changedMeanwhile == 2) return stop(NotSaved.CHANGED)
                    if (second is Found.Newer && signer !is LocalSigner) {
                        synchronized(lock) { if (!gone()) _signingAgain.value += weekId }
                    }
                }
                found = second.takeIf { it != Found.Same }
                continue
            }
            if (!r.publish(event, plan)) return stop(NotSaved.UNCONFIRMED)
            changedMeanwhile = 0
            synchronized(lock) {
                // Sent for an account that has signed out since: the phone still holds it as unsent, and will find it.
                if (gone()) return null
                record.savedEdits = edit
                record.shown = event.version()
                record.base = plan
                record.sent = emptyList()
                record.unchecked = null
                _staleWeeks.value -= weekId
                _lastSaved.value = System.currentTimeMillis()
                _error.value = null
                if (!record.dirty) {
                    settled(weekId, record)
                    // Show the saved stamps, but never over an edit made while this was saving.
                    putWeek(weekId, PlannerWeekState.Loaded(plan, readOnly = false))
                    remember()
                    return WriteResult.Ok(weekId)
                }
                remember()
            }
        }
    }

    /** The cook tapped Retry on a week whose changes weren't saved. */
    fun retrySave(weekId: String) {
        synchronized(lock) {
            val record = records[weekId] ?: return
            record.tapped = true
            record.refused = false
            saveJobs.remove(weekId)?.cancel()
        }
        viewModelScope.launch(Dispatchers.Default) { performSave(weekId) }
    }

    /** Flush all pending debounced saves immediately. */
    suspend fun saveNow() {
        synchronized(lock) {
            saveJobs.values.forEach { it.cancel() }
            saveJobs.clear()
        }
        sendUnsaved()
    }

    /**
     * Also tries again for edits whose last save failed, each on its own: one signer prompt
     * can't hold up the rest. Edits about to be saved are left to that.
     */
    private suspend fun sendUnsaved() {
        restore()
        val ids = synchronized(lock) { records.filterValues { it.dirty }.keys.filter { it !in saveJobs } }
        coroutineScope { for (id in ids) launch { performSave(id) } }
    }

    /** True while [weekId] has an edit that isn't saved yet. */
    fun isDirty(weekId: String): Boolean = synchronized(lock) { hasUnsavedEdit(weekId) }

    /** An edit to [weekId] that no finished save included. Call with [lock] held. */
    private fun hasUnsavedEdit(weekId: String): Boolean = records[weekId]?.dirty == true

    // ---- changes waiting on the phone ----------------------------------------

    /** Keep what's unsent on the phone, as it is now. Call with [lock] held, after every change to it. */
    private fun remember() {
        val author = boundAccountKey ?: return
        // Or it would replace what hasn't been read yet.
        if (!restored) return
        val weeks = records.filterValues { it.dirty }.mapNotNull { (id, record) ->
            PlannerLogic.planOf(_weeks.value[id])?.let {
                val about = record.choice?.takeIf { choice -> !choice.aboutEarlier }?.newer
                UnsentPlan(
                    id, it, record.base, record.shown, record.sent, record.unchecked, record.earlier,
                    about?.let { a -> AskedAbout(a.version, a.plan, a.deleted) },
                )
            }
        }
        repo?.keepUnsent(author, UnsentPlans(weeks, unchecked))
    }

    /** Puts back the changes that were unsent when the app closed, or when this account signed out. */
    private suspend fun restore() {
        restoring.withLock {
            val r = repo ?: return
            val startedIn: Int
            val author: String
            synchronized(lock) {
                if (restored) return
                startedIn = generation
                author = boundAccountKey ?: return
            }
            val unsent = r.readUnsent(author) ?: return
            synchronized(lock) {
                if (startedIn != generation) return
                unchecked = unsent.unchecked
                for (week in unsent.weeks) {
                    val changed = records[week.weekId]?.takeIf { it.dirty }
                    if (changed != null) {
                        // Changed while the phone couldn't be read: both are the cook's.
                        changed.earlier = week
                        if (changed.choice == null) addEarlier(week.weekId, changed)
                        continue
                    }
                    val record = WeekRecord().apply {
                        edits = 1
                        shown = week.version
                        base = week.base
                        sent = week.sent
                        this.unchecked = week.unchecked
                        earlier = week.earlier
                    }
                    records[week.weekId] = record
                    putWeek(week.weekId, PlannerLogic.afterMutation(week.mine))
                    // The same question as before, whatever relays have now.
                    val about = week.askedAbout?.let(::found)
                    val combined = about?.let { combine(week.weekId, record, week.mine, it) }
                    if (about != null && combined != null && combined.conflicts.isNotEmpty()) {
                        ask(week.weekId, record, about, combined)
                    } else {
                        addEarlier(week.weekId, record)
                    }
                    record.recheck = record.choice != null
                }
                // Only now, or a part of them could replace all of them on the phone.
                restored = true
                remember()
            }
        }
    }

    // ---- logout -------------------------------------------------------------

    fun clear() = synchronized(lock) {
        generation++
        loadJob?.cancel()
        loadJob = null
        saveJobs.values.forEach { it.cancel() }
        saveJobs.clear()
        records.values.forEach { it.resend?.cancel() }
        records.clear()
        restored = false
        unchecked = emptySet()
        repo?.reset()
        _weeks.value = emptyMap()
        _staleWeeks.value = emptySet()
        _newerVersions.value = emptyMap()
        _unsaved.value = emptyMap()
        _savingWeeks.value = emptySet()
        _signingAgain.value = emptySet()
        _refreshingWeeks.value = emptySet()
        _currentWeekId.value = Week.currentWeekId()
        _loading.value = false
        _initialized.value = false
        _error.value = null
        _saving.value = false
        _lastSaved.value = null
        _canWrite.value = canWriteProvider()
        // Or work still under way could put this account's unsent changes back on screen.
        boundAccountKey = null
        // Keep hasBoundIdentity / boundCanWrite — bind() owns identity tracking.
    }

    /** Call with [lock] held. */
    private fun putWeek(weekId: String, state: PlannerWeekState) {
        _weeks.value += (weekId to state)
    }

    private fun launchLoad(block: suspend () -> Unit): Job {
        loadJob?.cancel()
        val load = viewModelScope.launch(Dispatchers.Default) { block() }
        loadJob = load
        // On its own, so that leaving this week can't cancel a save halfway.
        viewModelScope.launch(Dispatchers.Default) {
            load.join()
            sendUnsaved()
        }
        return load
    }
}
