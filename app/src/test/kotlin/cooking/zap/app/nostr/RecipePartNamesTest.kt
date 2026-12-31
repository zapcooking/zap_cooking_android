package cooking.zap.app.nostr

import cooking.zap.app.mealplan.IngredientParser
import cooking.zap.app.nostr.RecipeParser.PartName
import cooking.zap.app.souschef.toComposeHandoffMarkdown
import cooking.zap.app.viewmodel.CookingViewModel
import cooking.zap.app.viewmodel.RecipeComposeViewModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Names of parts, such as "For the sauce", and any other `#` in a recipe (issue 385).
 *
 * The cases in `recipe_parts.vectors.json` hold what the website's own code answers, so a
 * failure here means the app reads or saves a recipe differently from the website.
 */
class RecipePartNamesTest {

    private val file = Json.parseToJsonElement(
        javaClass.getResource("/recipes/recipe_parts.vectors.json")!!.readText(),
    ).jsonObject
    private val cases = file.getValue("cases").jsonArray.map { it.jsonObject }

    /** Recipes with text the edit form has no field for (issue 529). */
    private val edits = file.getValue("edits").jsonArray.map { it.jsonObject }

    private val JsonObject.id get() = text("id")
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.texts(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }
    private fun JsonObject.names(key: String) = getValue(key).jsonArray.map {
        PartName(it.jsonObject.getValue("before").jsonPrimitive.int, it.jsonObject.text("name"))
    }

    private val recipes = cases.filter { it.getValue("recipe").jsonPrimitive.boolean }

    private fun recipe(content: RecipeParser.RecipeContent) = RecipeParser.Recipe(
        id = "", author = "a".repeat(64), dTag = "cake", title = "Cake", images = emptyList(), summary = null,
        publishedAt = 0L, hashtags = emptyList(), categories = emptyList(), content = content,
    )

    private fun case(id: String) = cases.single { it.id == id }.text("markdown")

    @Test
    fun theCasesAreThere() {
        assertEquals(32, cases.size)
        assertEquals(27, recipes.size)
        assertEquals(17, edits.size)
    }

    @Test
    fun theSameTextsAreRecipesAsOnTheWebsite() = cases.forEach {
        assertEquals(it.id, it.getValue("recipe").jsonPrimitive.boolean, RecipeParser.isRecipeContent(it.text("markdown")))
    }

    @Test
    fun ingredientsStepsAndNamesAreRead() = recipes.forEach {
        val read = RecipeParser.parseContent(it.text("markdown"))
        assertEquals(it.id, it.texts("ingredients"), read.ingredients)
        assertEquals(it.id, it.names("ingredientNames"), read.ingredientNames)
        assertEquals(it.id, it.texts("steps"), read.directions)
        assertEquals(it.id, it.names("stepNames"), read.directionNames)
        assertEquals(it.id, it.texts("ingredientLines"), read.ingredientLines)
        assertEquals(it.id, it.texts("stepLines"), read.directionLines)
    }

    /** What the editor does with a recipe nobody changes, and the next time as well. */
    @Test
    fun savingWithoutChangesKeepsEveryLine() = recipes.forEach {
        val saved = savedUnchanged(it.text("markdown"))
        assertEquals(it.id, it.text("saved"), saved)
        assertEquals(it.id, saved, savedUnchanged(saved))
    }

    @Test
    fun aRecipeInOurOwnFormat_isSavedAsTheSameText() {
        val same = recipes.filter { it.text("markdown") == it.text("saved") }
        assertEquals(14, same.size)
        same.forEach { assertEquals(it.id, it.text("markdown"), savedUnchanged(it.text("markdown"))) }
    }

    private fun savedUnchanged(markdown: String): String {
        val read = RecipeParser.parseForEditing(markdown)
        val form = RecipeParser.contentFromLines(
            read.chefNotes, read.details, read.ingredientLines, read.directionLines, read.additionalMarkdown,
            read.otherSections,
        )
        val saved = RecipeSerializer.toContent(recipe(form))
        // The same without going through the form.
        assertEquals(saved, RecipeSerializer.toContent(recipe(read)))
        return saved
    }

    @Test
    fun textTheFormHasNoFieldFor_isSavedAsOnTheWebsite() = edits.forEach {
        val saved = savedUnchanged(it.text("markdown"))
        assertEquals(it.id, it.text("saved"), saved)
        assertEquals(it.id, saved, savedUnchanged(saved))
        assertTrue(it.id, RecipeParser.isRecipeContent(saved))
    }

    /** The first ingredient and step typed over, and the prep time emptied. */
    @Test
    fun textTheFormHasNoFieldFor_staysWhenOtherThingsChange() = edits.forEach {
        val read = RecipeParser.parseForEditing(it.text("markdown"))
        val changed = RecipeParser.contentFromLines(
            read.chefNotes, read.details.copy(prepTime = null),
            listOf("rice") + read.ingredientLines.drop(1), listOf("Wash.") + read.directionLines.drop(1),
            read.additionalMarkdown, read.otherSections,
        )
        assertEquals(it.id, it.text("changed"), RecipeSerializer.toContent(recipe(changed)))
    }

    /** As on the website, a cook's own headings in the notes are part of the notes. */
    @Test
    fun theRecipePageReadsTheSameListsAsBefore_andTheWholeNotes() {
        fun page(id: String) = RecipeParser.parseContent(edits.single { it.id == id }.text("markdown"))
        assertEquals("Tip.\n\n## Topping\nButter.\n\n## Wine\n\nRed.", page("own-headings-in-the-free-text").chefNotes)
        val longer = page("longer-headings")
        assertEquals(listOf("egg", "salt") to listOf("Boil.", "Peel."), longer.ingredients to longer.directions)
        assertTrue(page("every-kind").otherSections.isEmpty())
    }

    @Test
    fun onlyALineOfItsOwnIsAName() {
        assertEquals("For the sauce", RecipeParser.partName("### For the sauce"))
        assertEquals("Sauce", RecipeParser.partName("  ######   Sauce "))
        listOf("# Note", "## Sauce", "###Sauce", "###", "####### Sauce", "#10 can", "Fold ### twice", "").forEach {
            assertNull(it, RecipeParser.partName(it))
        }
    }

    @Test
    fun namesStayOutOfCookModeAndTheGroceryList() {
        val cake = case("issue-example")
        val vm = CookingViewModel().apply {
            setMultiplier(2.0)
            start(recipe(RecipeParser.parseContent(cake)))
        }
        assertEquals(listOf("Open a #10 can of plums.", "Bake it.", "Whisk it."), vm.session.value!!.steps)
        assertEquals(3, vm.session.value!!.ingredients.size)
        assertEquals(
            listOf("1 cup flour", "2 eggs", "1 cup cream"),
            IngredientParser.extractIngredientsFromRecipe(cake),
        )
    }

    @Test
    fun aNumberSignKeepsItsPlaceOnTheGroceryList() {
        assertEquals(
            listOf("2 eggs", "#8 shrimp"),
            IngredientParser.extractIngredientsFromRecipe(case("number-sign-without-bullet")),
        )
        assertEquals(listOf("1 egg"), IngredientParser.extractIngredientsFromRecipe(case("other-number-sign-lines")))
    }

    @Test
    fun changingTheAmountsKeepsTheNames() {
        val twice = recipe(RecipeParser.parseContent(case("issue-example"))).toComposeHandoffMarkdown(2.0)
        assertTrue(twice, "\n### For the cake\n- 2 cup flour\n- 4 eggs\n### For the sauce\n- 2 cup cream\n" in twice)
        assertTrue(twice, "\n### For the sauce\n3. Whisk it.\n" in twice)
    }

    @Test
    fun theEditFormNumbersOnlySteps() {
        val rows = listOf("### For the cake", "Mix.", "Bake.", "### For the sauce", "Whisk.", "")
            .mapIndexed { i, text -> RecipeComposeViewModel.Row(i.toLong(), text) }
        assertEquals(listOf(null, 1, 2, null, 3, 4), RecipeComposeViewModel.stepNumbers(rows))
    }

    /** Enter or pasted text in a row (issue 530). */
    @Test
    fun aLineBreakInARowIsPublishedAsASpace() {
        fun lines(row: String) = RecipeComposeViewModel.publishedLines(row)
        assertEquals(listOf("Boil Then rest"), lines("Boil\nThen rest"))
        assertEquals(listOf("Boil. Rest. Eat."), lines(" Boil. \r\n\n  Rest.\u2028Eat.\n"))
        assertEquals(emptyList<String>(), lines(" \n "))
        assertEquals(
            listOf("Boil.", "### For the sauce", "Whisk. Pour."),
            lines("Boil.\n### For the sauce\nWhisk.\nPour."),
        )
        // The numbers in the form are the ones that get published.
        val rows = listOf("Mix.\nRest.", "### For the sauce\nWhisk.", "Pour.\n### To serve\nSlice.", "Eat.")
            .mapIndexed { i, text -> RecipeComposeViewModel.Row(i.toLong(), text) }
        assertEquals(listOf(1, null, 3, 5), RecipeComposeViewModel.stepNumbers(rows))
    }

    @Test
    fun namesAloneCannotBePublishedAsIngredients() {
        fun reason(ingredient: String) = RecipeComposeViewModel.blockReason(
            canSign = true, title = "Cake", categories = listOf("cake"),
            images = listOf(RecipeComposeViewModel.ImageItem(1, RecipeComposeViewModel.ImageItem.Status.Done("u"))),
            ingredients = listOf(RecipeComposeViewModel.Row(1, ingredient)),
            directions = listOf(RecipeComposeViewModel.Row(2, "Mix.")),
        )
        assertEquals("Add at least one ingredient.", reason("### For the sauce"))
        assertEquals("Add at least one ingredient.", reason("### For the sauce\n#### Cold"))
        assertNull(reason("### For the sauce\n1 cup cream"))
        assertNull(reason("#10 can of plums"))
    }

    @Test
    fun aRecipeWithoutNumberSigns_hasNoNamesAndTheSameLists() {
        val read = RecipeParser.parseContent(case("no-number-sign"))
        assertTrue(read.ingredientNames.isEmpty() && read.directionNames.isEmpty())
        assertEquals(read.ingredients, read.ingredientLines)
        assertEquals(read.directions, read.directionLines)
        // A short loose line among the steps is still left out, as before.
        val short = RecipeParser.parseContent("## Ingredients\n- egg\n\n## Directions\n1. Boil.\nEnjoy!")
        assertEquals(listOf("Boil."), short.directions)
        assertFalse(RecipeParser.isRecipeContent("## Ingredients\n- egg\n\n## Directions\n1. Boil.\nEnjoy!"))
    }
}
