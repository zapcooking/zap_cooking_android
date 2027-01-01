# Changelog

## [1.11.0]

🌱 Fresh is the main feed — Food posts from cooks our community knows. Fresh replaces OnlyFood, Trending and For You.

🍳 More recipes — The Recipes tab and category pages now load older recipes they used to skip.

📖 Recipe parts — Names such as "For the sauce" now show in the recipe, and stay there when you edit it.

✏️ Safer recipe edits — If you saved a newer version somewhere else, the app asks before yours replaces it.

🚩 Better reports — Report posts, recipes, comments and people with clearer reasons, and block the person right after. What you report is hidden on your phone.

⚡ Clearer zaps and payments — If something goes wrong, the app tells you whether nothing was paid or you should check your wallet first.

📝 Drafts — Drafts are kept when you're offline, and deleted drafts stay deleted. Article and recipe drafts from the website are no longer opened as notes.

🛒 Grocery lists and meal plan — Fixes for rare cases where a change could get lost.

📶 Better connections — The app reconnects by itself after the connection drops.

💬 Signer apps — With a signer app such as Amber, private replies and reactions now show under the post they belong to.

🛠️ Security and stability — Security fixes and many smaller improvements.

## [1.10.3]

🛒 Grocery lists and meal plan — The app now makes sure it has your newest version before it saves a change.

## [1.10.2]

📬 Messages with a signer app — If you sign in with a signer app such as Amber, the private messages you receive now show up in Messages. If your signer wants to approve them first, tap "Open with signer app".

💰 Your wallet stays yours — Setting up another wallet no longer deletes the recovery phrase already saved on your phone. The app can't show you that older phrase yet, so write it down before you switch. If your wallet can't connect, the app now says so and lets you try again.

⚡ Clearer payments — For zaps, Lightning addresses and offers, the app checks that the invoice matches the amount you agreed to before it pays. If you leave the wallet while a payment is sending, a message tells you how it ended.

✍️ Your text stays — If a post isn't published, the app keeps your text.

🍳 More cooks in Recipes — At most 4 recipes from the same cook in every 20 cards, as long as there are enough others to show.

👩‍🍳 Member badge: a chef hat on profiles shows who's a Cook+ member, in gold for Founders.

🛒 Grocery lists — Details saved on the website are kept when you change a list on your phone.

💬 Live chat — Older messages keep loading as you scroll back.

🛠️ Plus: Closing the Cheffy review page before its payment starts now cancels it, and we made security fixes across the app.

## [1.9.2]

#️⃣ Hashtags, OnlyFood and Trending are back — The service they used stopped working, so pages stayed empty. They now load from two other relays, and tell you when nothing could be reached instead of showing an empty page.

🔥 Trending has two views — Hot shows what is rising now. Top shows the most popular posts of the day, week, month, year or all time.

👋 Gone for now — Trending accounts, sorting on profiles, the Followers tab and the total number of people online came from the same service, and we have no replacement yet.

🚪 No more stuck start — If Trending was the last thing you had open, the app could stay on "Subscribing to feed…". It now opens.

📬 Your message inbox — auth.nostr1.com, the private message inbox many accounts used, is closing. If it was your only inbox, the app moves you to the Zap Cooking inbox. If you have other inboxes or use a signer app, open Messages to move. Old messages left on auth.nostr1.com can't be copied.

🛠️ Plus: Some recipes that closed the app or said "not found" when you opened them now open.

## [1.9.1]

📬 Your message inbox — auth.nostr1.com, the private message inbox many accounts used, has shut down. If it was your only inbox, the app moves you to the Zap Cooking inbox. If you have other inboxes or use a signer app, open Messages to move. Old messages left on auth.nostr1.com can't be copied.

🛠️ Plus: Some recipes that closed the app or said "not found" when you opened them, from a link or inside the app, now open.


## [1.9.0]

⚠️ Before you update — Connect to the internet, open your meal planner and grocery lists, and check that your latest changes also show on zap.cooking. Changes made offline in an older version can be lost. If anything is missing from the website, add it there first. Then open Keys from the menu and save your private key somewhere safe. We can't recover it for you.

🔑 Your key stays put — Pressing Back while creating an account could delete every private key on the phone. Signing in to an account already on the phone with its public key or a signer app could delete its key too. Both are fixed, but the update can't bring back a key that was already deleted.

🔐 A clearer backup PIN — The PIN for your Google Drive backup is now called your Zap Cooking backup PIN, and new ones are 6 to 8 digits. If yours is shorter, it still works. The app now tells you when a backup couldn't be loaded instead of blaming your PIN, and "Forgot backup PIN?" lists the other ways back in.

📅 A planner that keeps your changes — From this version on, meals you add offline stay on your phone and are sent when you reconnect. Changes from two devices are combined, and you choose only when both changed the same meal or note. A week that couldn't load no longer looks empty.

🛒 Safer grocery lists — Unsaved changes survive closing the app, changes from two devices are combined, and the list tells you when something hasn't been saved. One problem remains: saving a list here can remove details added on zap.cooking, such as which recipes an item is for and what you already have in My Kitchen. We're working on a fix.

🌱 Fresh — A new feed of food and drink posts, with a marker showing what's new since your last visit. New sign-ins start here. If you're already signed in, pick it from the feed menu.

📺 Live Video — Live streams now have their own feed instead of a strip above every other one, and you can keep watching in a small window while you use the rest of the app.

⚡ Zap instead — When an invoice in a post has expired or was already paid, you can zap the post's author the same amount.

🧑‍🍳 Cheffy — Cheffy tells you when it couldn't load your recipes, and reminds you to check every recipe yourself if you have an allergy.

🛠️ Plus: "Delete Relay Backup" in your wallet now deletes only wallet backups. Before, it could also delete your grocery lists and meal plans. The sign-in screen no longer downloads whole videos as background photos.


## [1.8.0]

💵 USD balance — The built-in wallet can now hold a dollar balance (USDB) alongside your sats. It's opt-in: nothing converts until you turn USD mode on, the two balances are never added together, and history shows each conversion in the currency it produced.

⚡ Wallet fixes — New Lightning addresses are now @sats.zap.cooking (existing @breez.tips addresses keep working). Transaction history appears as soon as an NWC wallet connects, Remove Wallet works again for custom wallets, and the zap button no longer shows on notes whose author can't receive zaps.

🗓️ Scheduled posts that send — Scheduling now runs on Zap Cooking's own scheduler, so scheduled posts go out again. The Scheduled tab lists every kind of post you can schedule (notes, replies, pictures, videos, polls, articles) with a preview, tells you plainly when one failed and why, and confirms a cancel only once it has really been cancelled.

✍️ Tidier composer — NSFW, proof of work and scheduling move into a More options panel, leaving the attach row for media, GIFs and polls. Posting from the OnlyFood feed now suggests food tags so your note shows up in the feed you wrote it from, and asks before posting without one.

🔍 Search is back — Search moves to a new backend, fixing searches that returned nothing for people, notes, recipes and @-mentions.

🎬 More media shows up — Videos shared from diVine and other NIP-71 apps now render as playable cards wherever they're quoted, reposted or linked. Images referenced by blossom: links load, and old-style #[1] mentions in older notes show names again.

📺 Better live streams — Dead and test streams no longer linger in the LIVE row, chat loads older messages as you scroll up, and zap totals add up across relays.

😀 Every emoji — The reaction picker now has the complete emoji set, including flags, with a new set of 24 quick reactions shared with iOS and web.

🔇 Mute, not block — "Block" is now called "Mute" everywhere, matching what it does. In threads, a muted person's reply can be revealed one at a time.

🔔 Plus: comments on recipes and articles now count as replies in notifications and reply counts; an optional "Hide bars while scrolling" setting under Interface, with a one-tap circle to bring the bars back; one account-switcher pill in the sidebar; a new egg-timer icon for Gadgets; and link previews no longer show stray codes like &#039; in titles.


## [1.7.0]

🛟 Data recovery — Lost follows, mutes, bookmarks, relay lists or profile details to another app overwriting them? Data recovery finds earlier versions of your lists on relays, shows you exactly what a restore would change, and puts them back with one confirmation.

💬 Complete comment threads — Replies to comments now show up in full, however deep the conversation goes, and replying to a comment keeps it in the same thread. Stray notes that only look like replies no longer clutter threads or inflate reply counts.

🏠 Choose your start tab — A new Startup setting under Interface lets you open the app on Feed or Recipes. Feed is now the default.

🎞️ GIFs from nostr.build — The GIF picker now searches gifs.nostr.build, with topic chips to start from, suggestions as you type, and a grid that keeps each GIF's shape. Picked GIFs post as GIFs (no longer converted to video), with their title filled in as alt text. The alt-text editor is also roomier, now opening as a full-width sheet.

🔗 Smarter links — Bare web addresses like zap.cooking are now tappable, including international domains, without swallowing trailing punctuation or mangling email addresses.

🎬 Plus: the screen stays awake while a video plays in your feed, and note details now show what kind of event you're looking at.


## [1.6.0]

📝 Drafts you can trust — Posts you've published no longer come back as drafts, and "Draft saved" only appears when something was actually saved. A restored draft now shows "Continuing your last draft" with a Discard option to start fresh.

⏱️ Safer undo countdown — If you leave the composer during the undo countdown and come back, your pending post keeps its own settings: private replies stay private, and gallery posts, scheduled posts, polls and content warnings go out exactly as you set them.

🖼️ Better attachments and alt text — Photos and media now sit as their own tiles on your draft, separate from your text, and can be reordered by dragging. Add image descriptions (alt text) for screen readers, or have Cheffy draft one for you with Cook+.

⚡ Wallet at a glance — A mini-wallet in the sidebar shows your balance (with a hide option), and you'll now be told within seconds if a connected NWC wallet has been revoked or isn't responding.

💱 Accurate payment history — Token transfers made from the same wallet in another app no longer show up as huge sats amounts; they're shown in their own units instead.

🔍 Search in the bottom bar — Search now has its own tab, and the wallet moves to the sidebar, matching the iOS app.

🎨 Plus: a simple System / Light / Dark appearance setting, poll authors can now see their own results and who voted, multiple cooking timers stack neatly instead of squeezing side by side, and a cleaner look for threads with no replies yet.


## [1.5.1]

🔧 Cheffy reliability — Improved authentication when communicating with Cheffy so requests are handled more consistently.

⚡ Better wallet reliability — Updated the Breez SDK and improved handling of pending Spark payments.

🛡️ Payment protection — Updated Branta protections and hardened payment retrieval.

✨ Cleaner posts — Reduced unnecessary blank space when displaying longer posts and rich content.

👤 Better sign-in experience — Improved the visibility and placement of the cancel option during sign-in.


## [1.5.0]

🍳 Plan with Cheffy — Let Cheffy build your weekly meal plan using real recipes from your Zap Cooking kitchen.

📅 Smarter meal planning — Choose the days and meal slots you want to plan, with support for breakfast, lunch, dinner, and other meal types.

🥦 Plan around your preferences — Cheffy can account for things like maximum cooking time, vegetarian meals, and ingredients you want to exclude.

👀 Preview before applying — Review Cheffy’s proposed week before it changes your planner. Existing meals can be preserved when filling open slots.

🛒 Planner + grocery flow — Recipes added by Cheffy continue through the existing meal planner and grocery-list workflow.

✨ Plus reliability improvements and additional testing around meal planning and recipe matching.


## [1.4.0]

🔐 Encrypted key import & export — Added NIP-49 support for password-encrypted ncryptsec keys. Import encrypted keys or create encrypted backups with improved validation and recovery tools.

🛡️ Safer payments with Branta — Lightning and on-chain payment destinations can now display Branta Guardrail verification before you send.

🔔 Better notifications — Notifications now open with their content expanded by default, making replies, zaps, polls, and referenced posts easier to read. A compact mode is still available in settings.

⚡ Broadcast anywhere — Broadcast public notes to your relays from feeds, threads, profiles, search, notifications, and more, with confirmation showing how many relays received the note.

❤️ Cleaner reactions and reposts — See who reacted or reposted with a cleaner, compact engagement view.

🍳 Better recipe discovery — Recipes embedded throughout the app are now clearly identified as recipes instead of generic articles, with improved recipe and article context in comments.

💬 More reliable replies — Fixed thread reply behavior so the reply composer stays connected to the note you actually opened.

🔑 Improved Google sign-in — Fixed account selection, retry behavior, and several Google authentication error states.

📱 Android 16 ready — Updated Zap Cooking for Android 16 / API 36 with additional compatibility and release-build improvements.


## [1.3.6]

🍳 Edit and delete published recipes — Update your own recipes directly from Android while keeping the same recipe link, photos, and original publish date. You can also remove recipes from the recipe detail screen, and deleted recipes now stay deleted after restarting the app.

📈 Recipe momentum — A new trend indicator shows recent recipe publishing activity across the community.

⚡ CLINK payments — Pay CLINK offers directly from posts, profiles, or the wallet. Profiles now combine Lightning zaps and CLINK into one simple payment flow.

💬 Better comments and profiles — Comments connected to external articles and websites now show the content they reference. Profiles also make it easier to view someone’s published recipes and comments.

✅ Clearer profiles — Improved verified badges, follow indicators, timestamps, and profile navigation.

🛡️ Better reporting and account information — Reports now confirm whether they were successfully sent before content is hidden. The About screen also shows membership information and links to Zap Cooking’s published policies.

🌐 More reliable relay coverage — Updated the default relay sets to remove a decommissioned relay and improve redundancy.

##[1.3.5]

🍳 My Kitchen — Saved recipes, published recipes, grocery lists, meal planning, and Nourish now live together in one personal kitchen hub.

🛒 Grocery lists and meal planning — Create private grocery lists, add ingredients directly from recipes, plan meals for the week, and turn your meal plan into a shopping list. Your kitchen stays synced with zap.cooking.

⚡ Easier Lightning payments — Lightning addresses and LNURL links in posts and messages now open as payment cards with an amount picker and QR option.

💬 Better conversations — Deep reply threads now collapse into a cleaner view and expand inline when you want to read more.

🖼️ Cleaner posts and media — Long posts no longer cut through images, carousels, quoted posts, or other embedded media. Development and test recipes are also hidden from public recipe feeds.

✨ UI and navigation polish — Improved profile tabs, Conversations, post actions, repost controls, hidden-content labels, Copy npub wording, recipe headers, direct messages, and My Kitchen navigation.

🔒 Safer recipe saves — Added protection against a cold session accidentally overwriting an existing saved-recipe collection.



##[1.3.4]

🍳 My Kitchen — Your personal hub in the Recipes tab: Saved, Published, Grocery, Planner, and Nourish in one place.

🛒 Grocery lists — Create encrypted lists, add ingredients from any recipe, and shop by category. Syncs with zap.cooking.

📅 Meal planner — Plan your week from saved or published recipes (or plain text), then generate a grocery list from the whole week. Syncs with the web.

🔒 Private by default — Meal plans and grocery lists are NIP-44 encrypted to your own keys. Relays only ever see ciphertext.

Plus: back-navigation returns to the My Kitchen section you left; recipe name chips show on grocery lists; first-save protection so a cold session can't overwrite your recipe collections.

##[1.3.3]

🍳 Sous Chef publish flow — Publish, Edit in composer, and Discard now do exactly what they say. Save to My Recipes publishes and bookmarks in one honest step, with a clear heads-up that it posts publicly.

📛 Cookbook is now My Recipes — same tab, clearer name. The authored sub-tab is now "Published."

👤 Fixed account switcher sometimes showing a bare npub instead of your name/photo after importing a key.

##[1.3.2]

🥦 Nourish Explore — Browse pantry-analyzed recipes ranked by Nourish score. Filter by high protein, under 600 kcal, low carb, no seed oils, no added sugar, or no red meat — and stack filters to find exactly what you're after.

📊 Nutrition estimates on Explore cards — Calories and protein per serving when available; rough estimates are labeled honestly.

Plus: Intelligence → Nourish opens Explore directly (no placeholder hub).

##[1.3.1]

## Update Post Modal for Cheffy Recipe 

- fix(cheffy): bound Note Review draft field so actions stay reachable

## [1.3.0]

### Cheffy Note Review

- Ask Cheffy about any dish photo on the feed: open a food note's menu and
  choose "Ask Cheffy about this dish" to get a drafted reply — a short,
  warm comment or a reverse-engineered recipe guess. You always edit
  before anything is posted, and the reply is signed by you.
- Free for Pro Kitchen members. Not a member? Buy a single draft for
  21 sats, paid straight from the built-in wallet (Spark or NWC) or any
  Lightning wallet via QR.
- Credits are tied to your Nostr key, not your device — drafts bought on
  zap.cooking work in the app, and drafts bought in the app work on the
  web.
- Optional "⚡🍳 via Cheffy" note on posted replies (on by default for
  recipe guesses, off for comments — your choice is remembered per mode).
- Notes with several photos get a picker so Cheffy looks at the right one.

## [1.2.1]

### Google Sign-In & Backup Fix

* Fixed Google sign-in for Zap Cooking Android.
* Restored Google Drive backup support for keys and app data.
* Moved Android OAuth configuration from the inherited Wisp project to Zap Cooking’s own Google Cloud project.
* Registered the Zap Cooking release signing certificate with Google so sign-in works with the published Android app.
* Added build documentation to help prevent future Google OAuth or signing-certificate mismatches.


## [1.2.0]

### What’s New

- Inline YouTube embeds now play directly in notes, replies, threads, and quoted posts.
- Improved quote previews, media handling, and note actions.
- Added quick actions for copying note text and npubs.
- More reliable link previews for modern websites.
- Fixed drafts that could reappear after deletion, logout, relay sync, or use on another device.
- Improved notification navigation back to the feed.
- Quoted notes from muted or unavailable accounts now fail gracefully instead of loading indefinitely.
- Cooking Utilities now remember the last-used tool and converter settings.
- Added a Clear action for converter inputs.
- General polish across feeds, recipes, drafts, quoted content, and utilities.


## [1.1.1] - 2026-07-03

### Zap Cooking Android Beta

- First native Android release of Zap Cooking
- Discover, publish, and save recipes on Nostr
- Browse the OnlyFood feed
- Create recipe posts and share what you are cooking
- Send Lightning zaps to cooks
- Built-in Spark wallet and NWC wallet support
- Group chats and encrypted direct messages
- Cheffy, your kitchen companion
