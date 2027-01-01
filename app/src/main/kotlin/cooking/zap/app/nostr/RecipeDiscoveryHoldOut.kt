package cooking.zap.app.nostr

/**
 * Accounts held out of recipe discovery: the Recipes tab, tag pages, Nourish's ranked
 * recipes, recipes in Fresh, Cheffy's Explore recipes, and the recipes and cooks
 * suggested at sign-up.
 *
 * Not a takedown. Links, search, the account's profile, and recipes someone saved or
 * planned still work, and so do its other posts in Fresh.
 *
 * Leave these out only after a page has been counted: they must not make it look like
 * the last one. Same list as web `src/lib/discovery/config.ts` and iOS
 * `RecipeDiscoveryHoldOut.swift`.
 */
object RecipeDiscoveryHoldOut {
    /** Public keys, 64 lowercase hex characters. */
    val PUBKEYS: Set<String> = setOf(
        // NYT Cooking Archiver: most of the newest recipes were from this one account.
        "e27610e47414e81cdfc112e19eadb4e6304fc0cb0dfb6b4bee0061ced16969f5",
    )

    fun contains(pubkey: String): Boolean = pubkey.lowercase() in PUBKEYS
}
