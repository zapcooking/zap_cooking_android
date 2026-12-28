package cooking.zap.app.ui.component

import cooking.zap.app.FeatureFlags
import cooking.zap.app.R
import cooking.zap.app.ui.component.BottomTab.BITES
import cooking.zap.app.ui.component.BottomTab.FEED
import cooking.zap.app.ui.component.BottomTab.MESSAGES
import cooking.zap.app.ui.component.BottomTab.NOTIFICATIONS
import cooking.zap.app.ui.component.BottomTab.RECIPES
import cooking.zap.app.ui.component.BottomTab.SEARCH
import cooking.zap.app.ui.screen.notInFreshText
import org.junit.Assert.assertEquals
import org.junit.Test

class BitesTabTest {
    @Test fun `Bites takes the place of Search in the bar`() {
        assertEquals(listOf(FEED, RECIPES, BITES, MESSAGES, NOTIFICATIONS), BottomTab.bottomBarTabs(readOnly = false, bites = true))
        assertEquals(listOf(FEED, RECIPES, BITES, NOTIFICATIONS), BottomTab.bottomBarTabs(readOnly = true, bites = true))
    }

    @Test fun `without the tab the bar is as it was`() {
        assertEquals(listOf(FEED, RECIPES, SEARCH, MESSAGES, NOTIFICATIONS), BottomTab.bottomBarTabs(readOnly = false, bites = false))
        assertEquals(listOf(FEED, RECIPES, SEARCH, NOTIFICATIONS), BottomTab.bottomBarTabs(readOnly = true, bites = false))
    }

    @Test fun `the bar follows the switch`() {
        assertEquals(BottomTab.bottomBarTabs(readOnly = false, bites = FeatureFlags.BITES_TAB_ENABLED), BottomTab.bottomBarTabs)
    }

    @Test fun `a creator is told where others can see the clip, as the website is set`() {
        assertEquals(R.string.bites_not_in_fresh_link, notInFreshText(limitedOnWebsite = true))
        assertEquals(R.string.bites_not_in_fresh_website, notInFreshText(limitedOnWebsite = false))
    }
}
