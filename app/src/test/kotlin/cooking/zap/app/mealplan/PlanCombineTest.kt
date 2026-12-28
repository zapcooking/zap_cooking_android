package cooking.zap.app.mealplan

import cooking.zap.app.mealplan.PlanCombine.Spot
import cooking.zap.app.repo.AskedAbout
import cooking.zap.app.repo.ListVersion
import cooking.zap.app.repo.SentPlan
import cooking.zap.app.repo.UnsentPlan
import cooking.zap.app.repo.UnsentPlans
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanCombineTest {

    private fun plan(days: String = "", rest: String = "", at: Int = 1) = Schema.MealPlan(
        Json.parseToJsonElement(
            """{"schemaVersion":1,"week":"2026-W29","days":{$days},"createdAt":$at,"updatedAt":$at${if (rest.isEmpty()) "" else ",$rest"}}""",
        ).jsonObject,
    )

    private fun text(t: String) = """{"type":"text","text":"$t"}"""
    private fun recipe(a: String, title: String) = """{"type":"recipe","a":"$a","title":"$title"}"""
    private fun dinner(day: String, meal: String, rest: String = "") = """"$day":{"slots":{"dinner":$meal}${if (rest.isEmpty()) "" else ",$rest"}}"""

    private fun assertSame(expected: Schema.MealPlan, actual: Schema.MealPlan) =
        assertEquals(expected.json - "createdAt" - "updatedAt", actual.json - "createdAt" - "updatedAt")

    /** Neither side has to choose, and [expected] is what's left. */
    private fun combines(base: Schema.MealPlan, mine: Schema.MealPlan, newer: Schema.MealPlan, expected: Schema.MealPlan) {
        val c = PlanCombine.combine(base, mine, newer)
        assertEquals(emptyList<Spot>(), c.conflicts)
        assertSame(expected, c.mine)
        assertEquals(c.mine, c.newer)
    }

    private val cod = dinner("mon", text("Cod"))
    private val soup = dinner("tue", text("Soup"))
    private val pizza = dinner("thu", text("Pizza"))

    @Test
    fun differentDays_bothAreKept() = combines(plan(cod), plan("$cod,$soup"), plan("$cod,$pizza"), plan("$cod,$pizza,$soup"))

    @Test
    fun differentMealsOnOneDay_bothAreKept() {
        fun day(vararg slots: String) = plan(""""mon":{"slots":{${slots.joinToString(",")}}}""")
        val lunch = """"lunch":${text("Salad")}"""
        val snack = """"snack":${text("Nuts")}"""
        val both = PlanCombine.combine(day(), day(lunch), day(snack))
        assertSame(day(snack, lunch), both.mine)
        assertEquals(emptyList<Spot>(), both.conflicts)
    }

    @Test
    fun nothingThereYet_isAllMine() = combines(plan(), plan(cod), plan(), plan(cod))

    @Test
    fun cleared_staysCleared() {
        val c = PlanCombine.combine(plan("$cod,$soup"), PlannerMutations.clearSlot(plan("$cod,$soup"), "mon", "dinner"), plan("$cod,$soup,$pizza"))
        assertEquals(null, c.mine.slot("mon", "dinner"))
        assertEquals(text("Pizza"), c.mine.slot("thu", "dinner").toString())
        assertTrue(c.mineChanged)
        assertEquals(emptyList<Spot>(), c.conflicts)
    }

    @Test
    fun clearedThere_staysCleared() = combines(plan("$cod,$soup"), plan("$cod,$soup,$pizza"), plan(soup), plan("$soup,$pizza"))

    @Test
    fun clearedOnOneSideAndChangedOnTheOther_asks() {
        for ((mine, newer) in listOf(plan() to plan(dinner("mon", text("Pie"))), plan(dinner("mon", text("Pie"))) to plan())) {
            val c = PlanCombine.combine(plan(cod), mine, newer)
            assertEquals(listOf(Spot("mon", "dinner")), c.conflicts)
            assertEquals(mine.slot("mon", "dinner"), c.mine.slot("mon", "dinner"))
            assertEquals(newer.slot("mon", "dinner"), c.newer.slot("mon", "dinner"))
        }
    }

    @Test
    fun sameMealChangedTwice_asksAboutThatOnly() {
        val mine = plan(dinner("mon", text("Pie")) + "," + soup)
        val c = PlanCombine.combine(plan(cod), mine, plan(dinner("mon", text("Curry")) + "," + pizza))
        assertEquals(listOf(Spot("mon", "dinner")), c.conflicts)
        assertSame(plan(dinner("mon", text("Pie")) + ",$pizza,$soup"), c.mine)
        assertSame(plan(dinner("mon", text("Curry")) + ",$pizza,$soup"), c.newer)
        assertTrue(c.mineChanged && c.newerChanged)
    }

    @Test
    fun theOthersChoiceWithNothingElseChanged_leavesNothingToSave() {
        val c = PlanCombine.combine(plan(cod), plan(dinner("mon", text("Pie"))), plan(dinner("mon", text("Curry"))))
        assertTrue(c.mineChanged)
        assertFalse(c.newerChanged)
    }

    @Test
    fun sameChangeOnBothSides_isNoConflict() {
        val c = PlanCombine.combine(plan(), plan(dinner("mon", text("Pie "))), plan(dinner("mon", text("Pie"))))
        assertEquals(emptyList<Spot>(), c.conflicts)
        assertFalse(c.mineChanged)
    }

    @Test
    fun sameRecipeUnderAnotherTitle_isNoConflict_butAnotherRecipeIs() {
        fun with(a: String, title: String) = plan(dinner("mon", recipe(a, title)))
        assertEquals(emptyList<Spot>(), PlanCombine.combine(plan(), with("30023:a:b", "Pie"), with("30023:a:b", "Best pie")).conflicts)
        assertEquals(1, PlanCombine.combine(plan(), with("30023:a:b", "Pie"), with("30023:a:c", "Pie")).conflicts.size)
    }

    @Test
    fun notes_areCombinedLikeMeals() {
        val base = plan(dinner("mon", text("Cod"), """"notes":"a""""), """"notes":"w"""")
        val mine = PlannerMutations.setWeekNotes(PlannerMutations.setDayNotes(base, "mon", ""), "mine")
        val c = PlanCombine.combine(base, mine, PlannerMutations.setDayNotes(base, "tue", "t"))
        assertEquals(emptyList<Spot>(), c.conflicts)
        assertEquals("mine", c.mine.notes)
        assertEquals(null, c.mine.day("mon")!!["notes"])
        assertEquals("\"t\"", c.mine.day("tue")!!["notes"].toString())
    }

    @Test
    fun conflicts_areInTheOrderOfTheWeek_withWeekNotesLast() {
        fun all(t: String) = plan(
            """"tue":{"notes":"$t"},"mon":{"notes":"$t","slots":{"dinner":${text(t)},"lunch":${text(t)}}}""", """"notes":"$t"""",
        )
        val c = PlanCombine.combine(plan(), all("x"), all("y"))
        assertEquals(
            listOf(Spot("mon", "lunch"), Spot("mon", "dinner"), Spot("mon", null), Spot("tue", null), Spot(null, null)),
            c.conflicts,
        )
        assertSame(all("x"), c.mine)
        assertSame(all("y"), c.newer)
    }

    @Test
    fun fieldsThisAppDoesNotKnow_followWhoeverChangedThem() {
        val was = plan(dinner("mon", """{"type":"text","text":"Cod","servings":2}""", """"mood":"a""""), """"color":"red","old":1""")
        val mine = PlannerMutations.setSlot(was, "tue", "dinner", PlannerMutations.textSlot("Soup"))
        val newer = plan(dinner("mon", """{"type":"text","text":"Cod","servings":4}""", """"mood":"b""""), """"color":"blue","extra":[1]""")
        val c = PlanCombine.combine(was, mine, newer)
        assertEquals(emptyList<Spot>(), c.conflicts)
        assertSame(PlannerMutations.setSlot(newer, "tue", "dinner", PlannerMutations.textSlot("Soup")), c.mine)
    }

    @Test
    fun fieldsThisAppDoesNotKnow_areKeptWhenOnlyMineHasThem() {
        val mine = plan(dinner("mon", text("Cod"), """"mood":"a""""), """"color":"red"""")
        combines(plan(), mine, plan(), mine)
    }

    @Test
    fun servingsChangedThereAndTheMealHere_asks() {
        val was = plan(dinner("mon", """{"type":"text","text":"Cod","servings":2}"""))
        val newer = plan(dinner("mon", """{"type":"text","text":"Cod","servings":4}"""))
        val mine = PlannerMutations.setSlot(was, "mon", "dinner", PlannerMutations.textSlot("Soup"))
        assertEquals(listOf(Spot("mon", "dinner")), PlanCombine.combine(was, mine, newer).conflicts)
    }

    @Test
    fun myOwnUnconfirmedSave_isNotSomebodyElsesChange() {
        val own = SentPlan(ListVersion(5, "a"), plan("$cod,$soup,$pizza"))
        fun combine(mine: Schema.MealPlan) = PlanCombine.combine(plan("$cod,$pizza"), mine, own.plan, own.version, listOf(own))
        // Changed again since.
        val changed = combine(plan("$cod,$pizza," + dinner("tue", text("Stew"))))
        assertEquals(emptyList<Spot>(), changed.conflicts)
        assertEquals(text("Stew"), changed.mine.slot("tue", "dinner").toString())
        // Changed back since, which looks like no change at all.
        val back = combine(plan("$cod,$pizza"))
        assertEquals(null, back.mine.slot("tue", "dinner"))
        assertEquals(text("Pizza"), back.mine.slot("thu", "dinner").toString())
        assertTrue(back.mineChanged)
    }

    private val soupSent = listOf(SentPlan(ListVersion(5, "a"), plan("$cod,$soup")))

    /** Made from this phone's unconfirmed save, or the same meal added by somebody else: nothing says which. */
    @Test
    fun laterVersionWithAMealFromMyUnconfirmedSave_asks() {
        for (mine in listOf(plan(cod), plan("$cod," + dinner("tue", text("Stew"))))) {
            val c = PlanCombine.combine(plan(cod), mine, plan("$cod,$soup,$pizza"), ListVersion(6, "b"), soupSent)
            assertEquals(listOf(Spot("tue", "dinner")), c.conflicts)
            assertEquals(mine.slot("tue", "dinner"), c.mine.slot("tue", "dinner"))
            assertSame(plan("$cod,$soup,$pizza"), c.newer)
        }
    }

    @Test
    fun earlierVersionWithAMealFromMyUnconfirmedSave_isSomebodyElses() {
        for (version in listOf(ListVersion(4, "b"), ListVersion(5, "b"))) {
            val c = PlanCombine.combine(plan(cod), plan(cod), plan("$cod,$soup"), version, soupSent)
            assertEquals(emptyList<Spot>(), c.conflicts)
            assertFalse(c.mineChanged)
        }
    }

    @Test
    fun deletedLater_whatICleared_isNotAskedAbout() {
        val sent = listOf(SentPlan(ListVersion(5, "a"), plan()))
        val c = PlanCombine.combine(plan(cod), plan(cod), plan(), ListVersion(6, ""), sent)
        assertEquals(emptyList<Spot>(), c.conflicts)
        assertSame(plan(), c.mine)
    }

    @Test
    fun whatAnOlderAppShowedAsSaved_isNotSomebodyElsesChange() {
        fun combine(mine: Schema.MealPlan) =
            PlanCombine.combine(plan(), mine, plan("$cod,$pizza"), ListVersion(6, "b"), shownAsSaved = plan(cod))
        for (mine in listOf(plan(), plan(dinner("mon", text("Pie"))))) {
            val c = combine(mine)
            assertEquals(emptyList<Spot>(), c.conflicts)
            assertEquals(mine.slot("mon", "dinner"), c.mine.slot("mon", "dinner"))
            assertEquals(text("Pizza"), c.mine.slot("thu", "dinner").toString())
        }
    }

    @Test
    fun spotsToAskAbout_areAskedAboutUnlessTheyAreTheSame() {
        val ask = setOf(Spot("mon", "dinner"), Spot("tue", "dinner"))
        val c = PlanCombine.combine(plan("$cod,$soup"), plan(soup), plan("$cod,$soup"), ask = ask)
        assertEquals(listOf(Spot("mon", "dinner")), c.conflicts)
    }

    @Test
    fun twice_changesNothingMore() {
        val once = PlanCombine.combine(plan(cod), plan("$cod,$soup"), plan("$cod,$pizza"))
        val twice = PlanCombine.combine(plan(cod), plan("$cod,$soup"), once.mine)
        assertEquals(once.mine, twice.mine)
        assertFalse(twice.mineChanged)
    }

    @Test
    fun unsentChanges_comeBackFromThePhoneAsTheyWere() {
        val unsent = UnsentPlans(
            listOf(
                UnsentPlan("2026-W29", plan("$cod,$soup", """"color":"red""""), plan(cod), ListVersion(5, "a"), listOf(SentPlan(ListVersion(6, "b"), plan(soup))), plan(pizza)),
                UnsentPlan(
                    "2026-W30", plan(), null, ListVersion.NONE, emptyList(),
                    earlier = UnsentPlan("2026-W30", plan(soup), plan(cod), ListVersion(5, "a"), emptyList()),
                ),
            ),
            setOf("x"),
        )
        assertEquals(unsent, UnsentPlans.decode(unsent.encode()))
    }

    @Test
    fun whatTheCookWasAskedAbout_comesBackFromThePhoneAsItWas() {
        val asked = UnsentPlan(
            "2026-W29", plan(soup), plan(cod), ListVersion(5, "a"), emptyList(),
            askedAbout = AskedAbout(ListVersion(7, "c"), plan(pizza)),
        )
        val deleted = asked.copy(weekId = "2026-W30", earlier = asked.copy(onlyAsks = true), askedAbout = AskedAbout(ListVersion(8, ""), plan(), deleted = true))
        val unsent = UnsentPlans(listOf(asked, deleted))
        assertEquals(unsent, UnsentPlans.decode(unsent.encode()))
    }

    /** As the app wrote them before it kept what the cook was asked about. */
    @Test
    fun unsentChangesFromAnOlderApp_stillLoad() {
        val old = """{"weeks":[{"id":"2026-W29","mine":${plan("$cod,$soup").json},"base":${plan(cod).json},"at":5,"versionId":"a",""" +
            """"sent":[{"at":6,"versionId":"b","plan":${plan(soup).json}}],"unchecked":${plan(pizza).json},""" +
            """"earlier":{"id":"2026-W29","mine":${plan(soup).json}}}],"unchecked":["x"]}"""
        val week = UnsentPlan(
            "2026-W29", plan("$cod,$soup"), plan(cod), ListVersion(5, "a"),
            listOf(SentPlan(ListVersion(6, "b"), plan(soup))), plan(pizza),
            earlier = UnsentPlan("2026-W29", plan(soup), null, ListVersion.NONE, emptyList()),
        )
        assertEquals(UnsentPlans(listOf(week), setOf("x")), UnsentPlans.decode(old))
    }

    @Test
    fun whatTheCookWasAskedAbout_unreadable_leavesTheirChanges() {
        val week = UnsentPlan("2026-W29", plan(soup), plan(cod), ListVersion(5, "a"), emptyList())
        val text = UnsentPlans(listOf(week)).encode()
        for (damaged in listOf("5", "{}", "[]", """{"at":7,"versionId":"c","plan":{"days":5}}""")) {
            val stored = text.replaceFirst("{\"id\":", "{\"askedAbout\":$damaged,\"id\":")
            assertTrue(damaged in stored)
            assertEquals(listOf(week), UnsentPlans.decode(stored).weeks)
        }
    }
}
