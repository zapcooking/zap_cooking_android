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
     * feed land on OnlyFood, and no socket to the feed relay is ever opened.
     */
    const val FRESH_FEED_ENABLED = true

    /**
     * Recipe comments (#291): the comment thread on the recipe screen AND replies to
     * recipes going out as comments (kind 1111) instead of ordinary posts. One switch
     * for both, so no version sends comments it can't show. Off until Auditor has
     * passed both parts and Seth has said yes.
     */
    const val RECIPE_COMMENTS_ENABLED = false
}
