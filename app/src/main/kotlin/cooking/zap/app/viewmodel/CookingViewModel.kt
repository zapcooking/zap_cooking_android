package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import cooking.zap.app.nostr.IngredientScaler
import cooking.zap.app.nostr.RecipeParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** One cook's run through a recipe. The recipe's text is copied in, so an edit
 *  or a delete elsewhere can't change it while they cook. */
data class CookingSession(
    val title: String?,
    /** In the recipe page's order, never scaled or edited. */
    val steps: List<String>,
    /** Already scaled for the servings picked on the recipe page. */
    val ingredients: List<String>,
    val servings: String?,
    val step: Int = 0,
    val ingredientsOpen: Boolean = false,
    /** Done was tapped, so the next start begins at step 1. */
    val finished: Boolean = false,
) {
    val isFirstStep: Boolean get() = step == 0
    val isLastStep: Boolean get() = step == steps.lastIndex
}

/**
 * Step-by-step cooking for one open recipe page: the servings picked there, and
 * where the cook is. Lives as long as that page does, so leaving the cooking
 * screen or a rebuilt activity (dark mode, text size) keeps the place, and
 * another recipe starts on its own. Nothing here is saved, sent or published.
 */
class CookingViewModel : ViewModel() {

    private val _multiplier = MutableStateFlow(1.0)
    val multiplier: StateFlow<Double> = _multiplier

    private val _session = MutableStateFlow<CookingSession?>(null)
    val session: StateFlow<CookingSession?> = _session

    fun setMultiplier(value: Double) {
        _multiplier.value = value
    }

    /** Starts at step 1, or goes back to the step the cook left without Done.
     *  A recipe whose steps are different now starts over, since the old place
     *  could be another step. */
    fun start(recipe: RecipeParser.Recipe) {
        val multiplier = _multiplier.value
        val content = recipe.content
        if (content.directions.isEmpty()) return
        val fresh = CookingSession(
            title = recipe.title,
            steps = content.directions.toList(),
            ingredients = content.ingredients.map { IngredientScaler.scaleLine(it, multiplier) },
            servings = content.details.servings?.let { IngredientScaler.scaleLine(it, multiplier) },
        )
        _session.update { left ->
            if (left == null || left.finished || left.steps != fresh.steps) fresh
            else fresh.copy(step = left.step, ingredientsOpen = left.ingredientsOpen)
        }
    }

    /** Stays on the last step: only Done ends cooking. */
    fun next() = _session.update { it?.copy(step = (it.step + 1).coerceAtMost(it.steps.lastIndex)) }

    fun back() = _session.update { it?.copy(step = (it.step - 1).coerceAtLeast(0)) }

    fun toggleIngredients() = _session.update { it?.copy(ingredientsOpen = !it.ingredientsOpen) }

    /** Keeps the session, so the screen has its last step to show while it closes. */
    fun finish() = _session.update { it?.copy(finished = true) }
}
