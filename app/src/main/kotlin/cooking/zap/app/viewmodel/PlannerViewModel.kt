package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cooking.zap.app.mealplan.MealPlanFetchResult
import cooking.zap.app.mealplan.MealPlanGeneration
import cooking.zap.app.mealplan.PlannerLogic
import cooking.zap.app.mealplan.PlannerMutations
import cooking.zap.app.mealplan.PlannerWeekState
import cooking.zap.app.mealplan.Schema
import cooking.zap.app.mealplan.Week
import cooking.zap.app.repo.PlannerRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
 * prefetch, refresh flushes pending saves first, logout clears timers + state.
 *
 * Sealed week states ([PlannerWeekState]) are the investigation's new-pattern
 * flag — Loading | LoadFailed | Empty | Loaded(plan, readOnly) | DecryptFailed.
 *
 * A save replaces the whole week, so: a week that didn't load can't be changed, a
 * save that finishes late never puts its older plan back over a newer edit, and
 * nothing started for one account is applied to the next ([generation]).
 */
class PlannerViewModel : ViewModel() {

    companion object {
        const val SAVE_DEBOUNCE_MS = 2_000L
    }

    private val _weeks = MutableStateFlow<Map<String, PlannerWeekState>>(emptyMap())
    val weeks: StateFlow<Map<String, PlannerWeekState>> = _weeks.asStateFlow()

    private val _staleWeeks = MutableStateFlow<Set<String>>(emptySet())
    /** Weeks on screen whose last load didn't reach enough relays, so they may be out of date. */
    val staleWeeks: StateFlow<Set<String>> = _staleWeeks.asStateFlow()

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
    private var bound = false
    /** Last [bind] account key — identity change clears timers + sealed weeks. */
    private var boundAccountKey: String? = null
    /** Last [bind] write capability — READ_ONLY→signing must refetch/decrypt. */
    private var boundCanWrite: Boolean? = null
    private var hasBoundIdentity = false

    private var loadJob: Job? = null
    private val saveJobs = HashMap<String, Job>()
    private val loadMutex = Mutex()

    /** Guards the week map together with everything below. Never held while suspended. */
    private val lock = Any()
    /** Edits made to each week, and how many of them the last finished save included. */
    private val edits = HashMap<String, Int>()
    private val savedEdits = HashMap<String, Int>()
    /** Date (seconds) of the version of each week on screen. */
    private val versions = HashMap<String, Long>()
    /** One save or delete at a time per week; the next one waits, then saves the latest plan. */
    private val writeLocks = HashMap<String, Mutex>()
    private var savesRunning = 0
    /** Goes up in [clear], so work for the last account is dropped. */
    private var generation = 0

    /**
     * How many times [scheduleSave] has been invoked on this instance.
     * Load-bearing for Cheffy apply: seven meals must increment this once,
     * not seven times. Debounce coalescing would hide a loop of [setSlot]
     * if tests only counted [PlannerRepository.saveMealPlan] after 2s.
     */
    internal var scheduledSaveCount: Int = 0
        private set

    val writeResults: SharedFlow<PlannerRepository.WriteResult>
        get() = requireNotNull(repo).writeResults

    /**
     * Bind the active [PlannerRepository]. Pass [accountKey] (active pubkey or
     * null when logged out) so logout / account switch clears state without
     * wiping on every Recipes-tab re-entry. Write-capability flips (e.g.
     * READ_ONLY → signing) also clear so [load] refetches instead of treating
     * prior Empty/Loaded weeks as already loaded.
     */
    fun bind(
        repo: PlannerRepository,
        canWriteProvider: () -> Boolean,
        accountKey: String? = null,
    ) {
        val canWriteNow = canWriteProvider()
        val identityChanged = hasBoundIdentity &&
            (boundAccountKey != accountKey || boundCanWrite != canWriteNow)
        if (identityChanged) {
            clear()
        }
        hasBoundIdentity = true
        boundAccountKey = accountKey
        boundCanWrite = canWriteNow
        this.repo = repo
        this.canWriteProvider = canWriteProvider
        _canWrite.value = canWriteNow
        bound = true
    }

    // ---- navigation / load --------------------------------------------------

    /** Load current week + neighbors (one multi-#d fetch). */
    fun load() {
        _canWrite.value = canWriteProvider()
        launchLoad {
            loadWeeks(PlannerLogic.neighborhood(_currentWeekId.value))
        }
    }

    /** Force-refetch neighborhood — saves unsaved edits first. The weeks stay on screen. */
    fun refresh() {
        // On its own, so that leaving this week can't cancel a save halfway.
        val saving = viewModelScope.launch(Dispatchers.Default) { flushPendingSaves() }
        launchLoad {
            saving.join()
            loadWeeks(PlannerLogic.neighborhood(_currentWeekId.value), force = true)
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

    private suspend fun loadWeeks(weekIds: List<String>, force: Boolean = false) {
        val r = repo ?: return
        loadMutex.withLock {
            val startedIn: Int
            val targets = synchronized(lock) {
                startedIn = generation
                // A week left in Loading by a cancelled load, or one that didn't load, is tried again.
                val loaded = _weeks.value
                    .filterValues { it !is PlannerWeekState.Loading && it !is PlannerWeekState.LoadFailed }.keys
                PlannerLogic.fetchTargets(weekIds, loaded, weekIds.filterTo(HashSet(), ::hasUnsavedEdit), force)
                    .onEach { id -> if (id !in loaded) putWeek(id, PlannerWeekState.Loading) }
            }
            if (targets.isEmpty()) {
                _initialized.value = true
                return
            }
            _loading.value = true
            try {
                var failure: String? = null
                val results = try {
                    r.fetchMealPlans(targets)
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
                _loading.value = false
            }
        }
    }

    /** Put one loaded week on screen, unless what's there is newer. Call with [lock] held. */
    private fun applyLoaded(weekId: String, result: MealPlanFetchResult?) {
        // Edited while this load was under way.
        if (hasUnsavedEdit(weekId)) return
        val onScreen = _weeks.value[weekId]
            ?.takeIf { it !is PlannerWeekState.Loading && it !is PlannerWeekState.LoadFailed }
        val version = versions[weekId] ?: 0L
        val fetched = when (result) {
            is MealPlanFetchResult.Ok -> result.event.created_at
            is MealPlanFetchResult.DecryptFailed -> result.event?.created_at ?: 0L
            else -> 0L
        }
        if (onScreen != null) {
            // Relays didn't answer, or the same version couldn't be unlocked this time.
            if (result is MealPlanFetchResult.Unavailable ||
                (result is MealPlanFetchResult.DecryptFailed && onScreen is PlannerWeekState.Loaded && fetched == version)
            ) {
                _staleWeeks.value += weekId
                return
            }
            // An older version, or none, after a save made here.
            if (fetched < version) {
                _staleWeeks.value -= weekId
                return
            }
        }
        versions[weekId] = fetched
        if (result is MealPlanFetchResult.Ok && result.mayBeOutOfDate) _staleWeeks.value += weekId
        else _staleWeeks.value -= weekId
        putWeek(weekId, PlannerLogic.toWeekState(weekId, result))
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
        if (!PlannerLogic.canMutate(state)) return false
        val plan = PlannerLogic.planOf(state) ?: return false
        val transformed = transform(plan)
        if (transformed.json == plan.json) return false
        putWeek(weekId, PlannerLogic.afterMutation(transformed))
        edits[weekId] = (edits[weekId] ?: 0) + 1
        scheduleSave(weekId)
        true
    }

    /** Refused for a week that didn't load: nobody has seen what would be deleted. */
    fun deleteWeek(weekId: String) {
        val startedIn: Int
        synchronized(lock) {
            when (_weeks.value[weekId]) {
                null, is PlannerWeekState.Loading, is PlannerWeekState.LoadFailed -> return
                else -> Unit
            }
            startedIn = generation
            saveJobs.remove(weekId)?.cancel()
        }
        viewModelScope.launch(Dispatchers.Default) {
            // Waits for a save already under way — otherwise it could land after the
            // delete and bring the plan back on relays.
            writeLock(weekId).withLock {
                val r = repo ?: return@launch
                val (priorUpdated, author) = synchronized(lock) {
                    if (startedIn != generation) return@launch
                    maxOf(PlannerLogic.planOf(_weeks.value[weekId])?.updatedAt ?: 0L, versions[weekId] ?: 0L) to
                        boundAccountKey
                }
                val result = r.deleteMealPlan(weekId, lastKnownUpdatedAt = priorUpdated, author = author)
                synchronized(lock) {
                    if (startedIn != generation) return@launch
                    when (result) {
                        is PlannerRepository.WriteResult.Ok,
                        is PlannerRepository.WriteResult.NoRelays,
                        -> {
                            // Even NoRelays: local reset (web resets after service call;
                            // surface NoRelays via writeResults).
                            saveJobs.remove(weekId)?.cancel()
                            savedEdits[weekId] = edits[weekId] ?: 0
                            putWeek(weekId, PlannerWeekState.Empty(Schema.createEmptyMealPlan(weekId)))
                            _error.value = if (result is PlannerRepository.WriteResult.NoRelays) {
                                "Meal plan delete reached 0 relays"
                            } else null
                        }
                        is PlannerRepository.WriteResult.SignerMissing ->
                            _error.value = "Cannot delete — no signer"
                        is PlannerRepository.WriteResult.SignerError ->
                            _error.value = result.message
                        is PlannerRepository.WriteResult.AccountChanged -> Unit
                    }
                }
            }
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

    private fun writeLock(weekId: String): Mutex =
        synchronized(lock) { writeLocks.getOrPut(weekId) { Mutex() } }

    /** An edit to [weekId] that no finished save included. Call with [lock] held. */
    private fun hasUnsavedEdit(weekId: String): Boolean =
        (edits[weekId] ?: 0) > (savedEdits[weekId] ?: 0)

    /** Saves the week as it is now. Waits for a save already under way. */
    private suspend fun performSave(weekId: String) {
        writeLock(weekId).withLock {
            val r = repo ?: return
            val startedIn: Int
            val edit: Int
            val author: String?
            val plan: Schema.MealPlan
            synchronized(lock) {
                val state = _weeks.value[weekId]
                if (!hasUnsavedEdit(weekId) || state !is PlannerWeekState.Loaded || state.readOnly) return
                startedIn = generation
                edit = edits[weekId] ?: 0
                author = boundAccountKey
                plan = state.plan
                savesRunning++
                _saving.value = true
            }
            var result: PlannerRepository.WriteResult? = null
            try {
                result = r.saveMealPlan(plan, author)
            } finally {
                synchronized(lock) {
                    if (startedIn == generation) {
                        savesRunning--
                        if (savesRunning == 0 && saveJobs.isEmpty()) _saving.value = false
                        result?.let { afterSave(weekId, edit, it) }
                    }
                }
            }
        }
    }

    /** Call with [lock] held, and only for the account that saved. */
    private fun afterSave(weekId: String, edit: Int, result: PlannerRepository.WriteResult) {
        when (result) {
            is PlannerRepository.WriteResult.Ok -> {
                saved(weekId, edit, result.plan)
                _lastSaved.value = System.currentTimeMillis()
                _error.value = null
            }
            is PlannerRepository.WriteResult.NoRelays -> {
                saved(weekId, edit, result.plan)
                _error.value = "Meal plan save reached 0 relays"
            }
            is PlannerRepository.WriteResult.SignerMissing ->
                _error.value = "Cannot save — no signer"
            is PlannerRepository.WriteResult.SignerError ->
                _error.value = result.message
            is PlannerRepository.WriteResult.AccountChanged -> Unit
        }
    }

    private fun saved(weekId: String, edit: Int, plan: Schema.MealPlan) {
        savedEdits[weekId] = edit
        versions[weekId] = maxOf(versions[weekId] ?: 0L, plan.updatedAt)
        // Show the saved stamps, but never over an edit made while this was saving.
        if (!hasUnsavedEdit(weekId)) putWeek(weekId, PlannerWeekState.Loaded(plan, readOnly = false))
    }

    /** Flush all pending debounced saves immediately. */
    suspend fun saveNow() = flushPendingSaves()

    /** Also tries again for edits whose last save failed. */
    private suspend fun flushPendingSaves() {
        val ids = synchronized(lock) {
            saveJobs.values.forEach { it.cancel() }
            saveJobs.clear()
            edits.keys.filter(::hasUnsavedEdit)
        }
        for (id in ids) performSave(id)
    }

    /** True while [weekId] has an edit that isn't saved yet. */
    fun isDirty(weekId: String): Boolean = synchronized(lock) { hasUnsavedEdit(weekId) }

    // ---- logout -------------------------------------------------------------

    fun clear() = synchronized(lock) {
        generation++
        loadJob?.cancel()
        loadJob = null
        saveJobs.values.forEach { it.cancel() }
        saveJobs.clear()
        edits.clear()
        savedEdits.clear()
        versions.clear()
        writeLocks.clear()
        savesRunning = 0
        repo?.reset()
        _weeks.value = emptyMap()
        _staleWeeks.value = emptySet()
        _currentWeekId.value = Week.currentWeekId()
        _loading.value = false
        _initialized.value = false
        _error.value = null
        _saving.value = false
        _lastSaved.value = null
        _canWrite.value = canWriteProvider()
        // Keep hasBoundIdentity / boundAccountKey / boundCanWrite — bind() owns identity tracking.
    }

    /** Call with [lock] held. */
    private fun putWeek(weekId: String, state: PlannerWeekState) {
        _weeks.value += (weekId to state)
    }

    private fun launchLoad(block: suspend () -> Unit) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.Default) { block() }
    }
}
