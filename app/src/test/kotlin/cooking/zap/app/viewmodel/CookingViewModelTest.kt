package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.RecipeParser
import cooking.zap.app.ui.screen.hasSteps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Numbers in the names are the spec's acceptance tests. Each view model stands
 *  for one open recipe page, as in Navigation. */
class CookingViewModelTest {

    private fun recipe(
        steps: List<String> = (1..5).map { "Step text $it, bake 20 minutes" },
        ingredients: List<String> = listOf("2 cups flour", "salt to taste"),
        servings: String? = "4",
        title: String = "Bread",
    ) = RecipeParser.Recipe(
        id = "id",
        author = "author",
        dTag = "bread",
        title = title,
        images = emptyList(),
        summary = null,
        publishedAt = 0L,
        hashtags = emptyList(),
        categories = emptyList(),
        content = RecipeParser.RecipeContent(
            details = RecipeParser.RecipeDetails(servings = servings),
            ingredients = ingredients,
            directions = steps,
        ),
    )

    private val vm = CookingViewModel()
    private val session get() = vm.session.value!!

    private fun cookTo(step: Int, recipe: RecipeParser.Recipe = recipe()) {
        vm.start(recipe)
        repeat(step - 1) { vm.next() }
        assertEquals(step - 1, session.step)
    }

    @Test
    fun `S1 S2 only a recipe with directions can be cooked`() {
        assertTrue(hasSteps(recipe()))
        assertFalse(hasSteps(recipe(steps = emptyList())))
        vm.start(recipe(steps = emptyList()))
        assertNull(vm.session.value)
    }

    @Test
    fun `S4 S5 amounts and servings follow the multiplier, step text doesn't`() {
        vm.setMultiplier(2.0)
        vm.start(recipe())
        assertEquals(listOf("4 cups flour", "salt to taste"), session.ingredients)
        assertEquals("8", session.servings)
        assertEquals(recipe().content.directions, session.steps)
    }

    @Test
    fun `S6 the recipe's text is fixed once cooking starts`() {
        val steps = mutableListOf("Mix", "Bake")
        val ingredients = mutableListOf("2 cups flour")
        vm.start(recipe(steps = steps, ingredients = ingredients))
        steps[0] = "Changed"
        steps.removeAt(1)
        ingredients.clear()
        assertEquals(listOf("Mix", "Bake"), session.steps)
        assertEquals(listOf("2 cups flour"), session.ingredients)
    }

    @Test
    fun `P1 sixteen steps, each once and in order, there and back`() {
        val steps = (1..16).map { "Do $it" }
        vm.start(recipe(steps = steps))
        val seen = mutableListOf(session.steps[session.step])
        while (!session.isLastStep) { vm.next(); seen += session.steps[session.step] }
        assertEquals(steps, seen)
        val back = mutableListOf(session.steps[session.step])
        while (!session.isFirstStep) { vm.back(); back += session.steps[session.step] }
        assertEquals(steps.reversed(), back)
    }

    @Test
    fun `P2 can't go before the first step or past the last`() {
        vm.start(recipe(steps = listOf("A", "B")))
        assertTrue(session.isFirstStep)
        assertFalse(session.isLastStep)
        vm.back()
        assertEquals(0, session.step)
        // A swipe on the last step must not end cooking.
        repeat(3) { vm.next() }
        assertEquals(1, session.step)
        assertTrue(session.isLastStep)
        assertFalse(session.finished)
    }

    @Test
    fun `P3 a one-step recipe is on its first and last step`() {
        vm.start(recipe(steps = listOf("Only")))
        assertTrue(session.isFirstStep)
        assertTrue(session.isLastStep)
    }

    @Test
    fun `P5 ingredients start closed, don't move the step, and stay open`() {
        cookTo(3)
        assertFalse(session.ingredientsOpen)
        vm.toggleIngredients()
        assertEquals(2, session.step)
        vm.next()
        assertEquals(3, session.step)
        assertTrue(session.ingredientsOpen)
        vm.toggleIngredients()
        assertFalse(session.ingredientsOpen)
    }

    @Test
    fun `R1 R2 R5 leaving without Done keeps the step and the servings`() {
        vm.setMultiplier(2.0)
        cookTo(4)
        // Exit and the back gesture only close the screen.
        assertEquals(2.0, vm.multiplier.value, 0.0)
        vm.start(recipe())
        assertEquals(3, session.step)
        assertEquals("4 cups flour", session.ingredients.first())
    }

    @Test
    fun `R3 servings changed in between update the amounts, not the step`() {
        vm.setMultiplier(2.0)
        cookTo(4)
        vm.setMultiplier(3.0)
        // Fixed until the cook starts again.
        assertEquals("4 cups flour", session.ingredients.first())
        vm.start(recipe())
        assertEquals(3, session.step)
        assertEquals("6 cups flour", session.ingredients.first())
        assertEquals("12", session.servings)
    }

    @Test
    fun `R4 after Done the next start is step 1`() {
        cookTo(5)
        vm.toggleIngredients()
        vm.finish()
        // Still there to draw while the screen closes.
        assertEquals(4, session.step)
        vm.start(recipe())
        assertEquals(0, session.step)
        assertFalse(session.finished)
        assertFalse(session.ingredientsOpen)
    }

    @Test
    fun `R7 another recipe page starts at step 1, and the first keeps its place`() {
        cookTo(4)
        val other = CookingViewModel()
        other.start(recipe(steps = listOf("X", "Y"), title = "Soup"))
        assertEquals(0, other.session.value!!.step)
        assertEquals("Soup", other.session.value!!.title)
        assertEquals(3, session.step)
    }

    @Test
    fun `a recipe whose steps changed starts over instead of at another step`() {
        cookTo(4)
        vm.start(recipe(steps = listOf("New first", "New second")))
        assertEquals(0, session.step)
        assertEquals("New first", session.steps[0])
    }
}
