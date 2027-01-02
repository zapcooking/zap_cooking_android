package cooking.zap.app

/** Central toggles for features not yet ready to ship. */
object FeatureFlags {
    /**
     * Note translation is powered by ML Kit, which depends on Google Play Services.
     * The zapstore (non-Play) build can't rely on that, so the translation UI is
     * hidden until it's reliably available. Flip to true to re-enable it everywhere.
     */
    const val TRANSLATION_ENABLED = false

    /**
     * Cheffy Note Photo Review (CHEFFY_NOTE_REVIEW_PLAN.md) — gates the
     * PostCard "Ask Cheffy about this dish" menu entry and the draft
     * modal. Flipped ON for release in Phase 6; the flag is RETAINED as
     * the kill switch (web precedent: `NOTE_REVIEW_POST_ENABLED` kept
     * post-launch) — do not delete it or inline its call sites.
     */
    const val NOTE_REVIEW_ENABLED = true

    /**
     * Plan with Cheffy (meal-planner port Phase 5). Entry points in the
     * planner header and empty banner. Enabled 2026-08-26 after the A14
     * device checklist passed — see #236 for the full results.
     */
    const val CHEFFY_MEAL_PLAN_ENABLED = true

    /**
     * "Generate with AI (Cook+)" in the composer's alt editor — ask-photo
     * with `purpose: "alt"` (docs/accessibility/alt-text-imeta-handoff.md
     * §4). Membership and rate limits are enforced server-side and fail
     * closed; this flag only hides the entry point. Kill-switch precedent:
     * NOTE_REVIEW_ENABLED — do not delete it or inline its call sites.
     */
    const val ALT_TEXT_AI_ENABLED = true

    /**
     * NIP-42 login to the curated feed relay (`wss://feed.zap.cooking`, build
     * spec §1 "Fresh feed relay"). Off: Fresh is free tier only, and a login
     * tells the relay who is reading. Consulted through
     * `FeedRelay.loginAllowed`, never directly. Turning it on is a product
     * decision (Cook+ topic feeds and history), not a bug fix.
     */
    const val FEED_RELAY_LOGIN_ENABLED = false

    /**
     * The Fresh feed (`wss://feed.zap.cooking`, build spec §1 "Fresh feed
     * relay"): the feed picker entry, the landing feed for new sign-ins
     * (`FeedChoiceStore`) and everything behind them. Off: the picker has no
     * Fresh entry, a stored Fresh choice and an account that never picked a
     * feed land on Follows, and no socket to the feed relay is ever opened.
     */
    const val FRESH_FEED_ENABLED = true

    /**
     * The OnlyFood feed: every post with a food tag, from anyone. Off since
     * Dec 2026 because it can show spam, and Fresh is the food feed now. Off:
     * no menu entry, no `onlyfood` route, no trust filter setting, and an
     * account with OnlyFood saved opens Fresh (`FeedChoiceStore`), which tells
     * it once. Kept one release as the way back; then the code goes.
     */
    const val ONLY_FOOD_ENABLED = false

    /**
     * The Trending feed: the most popular posts of a relay we don't run. Off
     * with OnlyFood, for the same reason and in the same way. Hashtag feeds,
     * search and a relay the member chose stay.
     */
    const val TRENDING_FEED_ENABLED = false

    /**
     * The For You feed: Follows and Extended Network with trending and hashtag
     * posts mixed in. Off with the two above; an account with it saved opens
     * Follows, the closest match, and is told nothing.
     */
    const val FOR_YOU_FEED_ENABLED = false

    /**
     * Step-by-step cooking: the recipe page's Start cooking button and the
     * screen behind it. Off: no button. Kept after release as the kill switch.
     */
    const val STEP_BY_STEP_COOKING_ENABLED = false

    /**
     * Recipe comments (#291): the comment thread on the recipe screen AND replies to
     * recipes going out as comments (kind 1111) instead of ordinary posts. One switch
     * for both, so no version sends comments it can't show. Off until Auditor has
     * passed both parts and Seth has said yes.
     */
    const val RECIPE_COMMENTS_ENABLED = false

    /**
     * Bites, short cooking clips: the side menu entry, the screen, and "View recipe" and
     * "More Bites" on a clip's own page, the camera, and posting. Off until Seth says yes.
     * Before that: a recording on a real phone, and a delete with a real signer app. The change
     * that turns it on also moves RECORD_AUDIO from the debug manifest to the main one.
     */
    const val BITES_ENABLED = false

    /**
     * Bites as a tab. One switch for three things that go together: the tab in the bottom bar,
     * Search moving out of the bar, and Bites showing only clips from cooks in Fresh. Off: the
     * bar, the side menu and Search are as they were, and Bites is open to everyone.
     *
     * Off until Seth says yes. Before that: "Ask to join Fresh" exists (`onAskToJoin` in
     * `BitesScreen`), and Seth has picked the text behind [BITES_LIMITED_ON_WEBSITE].
     */
    private const val BITES_TAB = false

    /** The tab needs Bites itself. */
    const val BITES_TAB_ENABLED = BITES_ENABLED && BITES_TAB

    /**
     * Whether Bites on zap.cooking also shows only cooks in Fresh, which decides what a creator
     * who isn't in Fresh is told. False is how the website is today, NOT a decision: Seth
     * answers this before the tab goes on (section 13.6 of the mobile spec).
     */
    const val BITES_LIMITED_ON_WEBSITE = false
}
