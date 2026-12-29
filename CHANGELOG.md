# Changelog — Room Browser (edisi WebView)

Semua perubahan penting pada aplikasi ini dicatat di sini, sejak commit
pertama edisi WebView (bootstrap dari *sibling* edisi Gecko, 24 Oktober
2026). Penomoran versi berlanjut dari penghitung bersama kedua edisi;
karena itu sejarah repo ini dimulai di sekitar v1.0.85 meski commit
pertamanya bertanggal 2026-10-24. Setiap rilis dipublikasikan otomatis
oleh CI hanya bila seluruh gate hijau (lint, unit test, E2E emulator)
dan APK-nya ditandatangani keystore produksi yang sertifikat
SHA-256-nya diverifikasi terhadap nilai yang di-pin di `ci.yml`.

Isi bullet adalah pesan commit asli (apa adanya, bahasa Inggris) agar
setiap baris bisa ditelusuri ke commit-nya.

## v1.0.182 dan sebelumnya

Commit-commit bootstrap (24 Oktober 2026) — port awal dari edisi
Gecko — tercakup dalam seksi v1.0.182 di bawah.

## v1.0.182 — 25 Oktober 2026

- e2e: port the migration-replay strip and the draft-epoch composer key from the gecko edition
- ui: port the agent header's one-line title fix from the gecko edition
- e2e: port the plugin card subtree fallback from the gecko edition
- e2e: port the bounds-capture card walk from the gecko edition
- defaults: google is the out-of-the-box engine, httpsUpgrade joins the default-off shields (ported from the gecko edition)
- test: the guard tests move with the new defaults (ported)
- agent: a module's activation is never a silent success, and the devtools fixture stops hunting the emulator (ported)
- test: the re-activation's count is provable in the module's own storage (ported)
- merge: per-session chat state, skills system, plan panel, wallet tools, google default, https-upgrade off, UA 156/158
- fix(agent,skills,engine): per-chat turn state, skill integrity, UA client hints
- fix(tasks): a declined scheduled run is not re-run in the same drain
- fix(engine): the neutralized UA can be null, so fall back to the stock string
- test(engine): pin the client-hint identity across every shipped Chrome preset
- fix(engine): read the mobile flag through the Java getter's Kotlin name
- test(e2e): prove the identity Google sees carries no embedded-browser tell
- fix(engine): Sec-CH-UA-Mobile contradicted the User-Agent on every phone
- fix(engine): lint refuses the restricted feature constant, suppress it as configure does
- fix(e2e): key the page-identity assertion on what the engine can install

## v1.0.183 — 25 Oktober 2026

- fix(identity): the high-entropy hints agree with the page, and name the gap when they cannot

## v1.0.184 — 25 Oktober 2026

- feat(identity): name the surface that makes a sign-in page call this an app
- fix(identity): the self-check is one tap away, and its own test compiles
- fix(ui): FactRow keeps its @Composable, and the new row gets only one
- docs(ui): the DNS note belongs to dnsSummary, not to the self-check
- refactor: remove the proxy feature
- style: drop the blank line ktlint refuses before the companion's brace

## v1.0.185 — 25 Oktober 2026

- fix(identity): ask the engine in the process that owns it

## v1.0.186 — 26 Oktober 2026

- fix(identity): measure X-Requested-With instead of trusting a dead flag
- style: order the new engine import where ktlint wants it
- fix(downloads): read blob: and data: files out of the page
- test(downloads): make the blob e2e test fail with a message, not a cast
- fix(downloads): sanitise a filename the page supplied
- fix(identity): report the X-Requested-With header honestly, and stop promising it away
- test(plugins): read the new chat's own count, and say why when it fails
- fix(identity): the e2e cannot cross-check a report from another process
- ci(e2e): give the emulator suite the time it actually takes
- docs(identity): correct what the emulator actually reported
- docs(identity): say what the allow-list call really is
- test(e2e): make the counter failure say which of its causes it hit
- fix(e2e): the diagnostics must compile
- test(plugins): scroll to the card when its node has no place in the window

## v1.0.187 — 26 Oktober 2026

- fix(rbcore): full Android redaction parity, multibyte-safe scanning, shared translate URL
- fix(desktop): repair the shell borrow crashes and wire the dead flows
- fix(browser): popups inherit private-tab privacy and external schemes hand off to the OS
- ci: atomic idempotent releases, honest quick-apk verification, universal APK + AAB
- fix(redaction): return the line-trimmer as a function, not a closure
- fix(ci): retry the asset upload across the uploads-host 404 race
- feat(downloads): universal download support for the Android edition
- fix(browser): read the storage-ask counter, do not delegate on it
- fix(ci): upload release assets through gh release upload, not a redirected POST
- ci(e2e): one retry for the classes that failed pass 1
- ci(e2e): parse the failed classes from the merged device XML

## v1.0.188 — 26 Oktober 2026

- test(e2e): find the counter's card every iteration; seed the provider we mean

## v1.0.189 — 27 Oktober 2026

- fix(identity): strip X-Requested-With from the main document Google's sign-in reads
- style: ktlint import ordering in GoogleIdentityE2eTest (assertNotEquals < assertNotNull)

## v1.0.190 — 28 Oktober 2026

- fix(identity): re-issue the sign-in redirects, and make per-site data clearing real
- fix(desktop-mode): turn overview mode on so the wide desktop layout fits the phone screen
- fix(identity): tune every UA's Chrome token to the engine's real Chrome version
- fix(identity): auto-recover Google's sign-in refusal instead of dead-ending
- fix(diagnostics): read the WebView provider identity through its real API
- fix(ci): repairs the first CI-covered push surfaced
- fix(engine): read the sign-in diagnostics through the facade, not webkit
- fix(identity): the shim presents the identity the wire carries

## v1.0.191 — 28 Oktober 2026

- fix(identity): no page-world identity JavaScript; Chromium-only UA presets
- style(adjustments): drop blank line before closing brace (ktlint fix)
- test(engine): fix run-648 unit-test failures from fe19dea fallout

## v1.0.192 — 28 Oktober 2026

- ci(e2e): smoke suite on push, full 108-test suite nightly

## v1.0.193 — 29 Oktober 2026

- engine(identity): pre-emptive XRW cleaner + no page-world scripts on sign-in hosts
- fix(engine): ktlint import order + blank-stamp semantics in RequestedWithCleaner

## v1.0.194 — 29 Oktober 2026

- engine(identity): Google-wide bare page world + opt-in per-device fingerprint
- test(identity): IIFE frame assertion follows the codebase semicolon convention

## v1.0.195 — 30 Oktober 2026

- engine(identity): the Google wire stamps Chrome, not nothing

## v1.0.196 — 30 Oktober 2026

Perbaikan jar/cookie dan identitas yang menutup halaman 400 Google pada percobaan masuk.

- engine(jar): the malformed-400 answer -- rejoin the Set-Cookie splits, erase the poisoned jar, one clean reload

## v1.0.197 — 5 November 2026

Kebijakan WebRTC default kini DEFAULT (sebelumnya RESTRICT_LOCAL_IP) — permintaan pemilik.

- domain(profile): WebRTC joins the compatibility-first defaults
- test(profile): pin the webrtc compatibility default

## v1.0.198 — 6 November 2026

- test(e2e): the owner's own test -- type the address, assert the password page

## v1.0.199 — 6 November 2026

- test(e2e): the submit button is 'Sign in' -- the run-667 dump settled it
- test(e2e): the submit button is below the fold -- hide the IME, then swipe
- test(e2e): all labels before the geometry filter -- the ifEmpty chain ate 'Next'

## v1.0.200 — 6 November 2026

- engine(google): follow the re-issued GET's redirects by hand -- the hop cookies were the session
- engine(google): a blank redirect Location declines -- URL(context, '') would have re-followed the hop

## v1.0.201 — 6 November 2026

Rilis pertama setelah fix kompilasi wire trace `RoomGoogleTrace`.

- engine(google): the wire trace -- every Google request states how it was served
- engine(google): the trace lambda answers true itself -- setCookie's return is not a contract

## v1.0.202 — 6 November 2026

**Fix akar masalah utama**: redirect 302 main-frame dikembalikan ke WebView sehingga `window.location` dan `dsh` (state flow login Google) terbaca oleh JavaScript — bukti `source-path` telemetri halaman berubah dari `/ServiceLogin` menjadi `/v3/signin/identifier`, dan email submit langsung diterima Google.

- engine(google): the main frame's redirect belongs to the WebView -- dsh lives in the Location

## v1.0.203 — 6 November 2026

Kriteria test live diperbarui: halaman password ATAU halaman tantangan "Verify it's you" dihitung sebagai bukti email diterima (reCAPTCHA = jawaban Google untuk IP datacenter CI, bukan bug engine).

- test(e2e): two pages are Google accepting the address -- the CI emulator only ever sees one

## v1.0.204 — 6 November 2026

Layar probe identitas kini menilai request yang benar-benar dikirim engine (disertai test `SignInDiagnosticsResolvedUserAgentTest` dan `WebViewClientHintsTest`).

- identity: the check screen finally grades the request the engine actually sends

## v1.0.205 — 7 November 2026

- docs: the changelog since the first build, and the dsh redirect post-mortem
- feat(macro+reset+back): macro automation, reset settings, and the honest Back
- fix(macro): the theme and card composables live in ui.common, not browser.ui.components
- fix(macro): compile round 2 — launcher callbacks off the composables, visibility, align
- fix(macro): compile round 3 — BrowserSession's real package, the graph hop, ProfileId construction
- feat(agent): create_macro / run_macro / macro_list — the chat agent authors and operates macros
- style(e2e): ktlint — drop the unused fail import, order MacroE2eTest imports
- style(e2e): order MacroE2eTest imports (ktlint, take 2)
- style: ktlint format over the macro surfaces (imports, braces, blanks)
- style(test): ktlint order MacroModelsTest imports (:core:domain test source set)
- test(headless): classify the macro tools — a new MACRO_TOOLS side with one honest refusal
- test(e2e): align the smoke suite with the new exit-dialog contract and the once-per-process bind

## v1.0.206 — 7 November 2026

- feat(localai): +12 registry-verified presets, and record the android/skills adoption

## v1.0.207 — 7 November 2026

- docs(changelog): regenerate through v1.0.206 [skip ci]
- feat(macro): tap-to-pick point capture and friendlier hand-authored steps
- fix(macro): import the systemBars/displayCutout/union extensions the macro list uses
- style(macro): kotlinx stays in the main import block; java imports go last

## v1.0.208 — 7 November 2026

- docs(changelog): regenerate through v1.0.207 [skip ci]
- test(macro): automated coverage for the pick-on-page feature
- test(macro): import MacroStep — the appliedTo tests reference it
- fix(macro): unwrap the JSON-encoded evaluateJs answer before reading the pick probe

## v1.0.209 — 11 November 2026

- docs(changelog): regenerate through v1.0.208 [skip ci]
- Modernize feel: shared motion + haptics + theme-aware macro chrome
- fix(lint): lexicographic import order in BrowserSheets + MacroEditorActivity
- fix(2fa+e2e): resolve the 2FA lock policy before any early return; make MacroE2eTest self-sufficient; discover an uncovered LocalAi family
- fix(e2e): UiObject2.setText is void in this uiautomator — verify via read-back, not the return value
- fix(e2e): judge sheet navigation by the destination, and match sheet rows by text

## v1.0.210 — 11 November 2026

- feat(assistant): Ask this page — a grounded one-shot AI assistant; verified duplicate/delete + a deeper reset sweep in MacroE2eTest
- fix(assistant): import the compose delegate getValue/setValue the state properties rely on
- fix(assistant): AgentSettings.defaultModel is nullable — safe-call before takeIf
- style(test): ktlint — collapse the aligned whitespace in PageAssistantPromptsTest
- fix(e2e): type into FRESH field nodes with an exact read-back; verify the reset-dialog click
- fix(assistant): collapse per line and drop empty lines — the JVM test caught interior blanks surviving the old regex chain

## v1.0.211 — 11 November 2026

- docs(changelog): regenerate through v1.0.210 [skip ci]

## v1.0.212 — 12 November 2026

- polish(ui): assistant sheet crossfades its states, retries and copies answers; haptic ticks app-wide; 48dp ask targets; library lists animate
- style(ui): unmerge the EmptyState signature line the previous edit collapsed

## v1.0.213 — 12 November 2026

- fix(macro): the editor survives the pick handoff in its own task and the browser returns it via a one-shot return intent
- style(macro): the deprecation suppression gets its own line

## v1.0.214 — 12 November 2026

- docs(changelog): regenerate through v1.0.213 [skip ci]
- test(assistant): poll the sheet state after the Ask-this-page click — the crossfade can outlast a single verify under full-suite load

## v1.0.215 — 14 November 2026

- feat(ui): horizontal circle row (Back/Forward/Reload/Share) atop Page Actions; bottom bar repurposed to Switch profile + Reload (Back/Forward/reload-omnibox retired); modernized chrome
- style(ui): drop the now-unused Refresh import from BrowserContent
- test(e2e): the navigation test waits for the Page Actions sheet to clear, and the reload step tolerates the in-flight 'Stop loading' desc
- fix(ui): reload owns the bottom-bar slot unconditionally (agent reaches via Page Actions sheet when the pill is off); test 8b drives the sheet path

## v1.0.216 — 14 November 2026

- feat(ui): the agent regains a permanent bottom-bar seat between Reload and Tabs — the pill setting governs only the pill, never the seat

## v1.0.217 — 14 November 2026

- style(ui): the Page Actions circle row drops its text labels — they clipped on narrow screens; icon-only 48dp chips, name kept in the semantics desc

## v1.0.218 — 28 November 2026

- feat(ui): long-press a link opens Chrome-style context sheet — open new/background/private tab, copy link or anchor text, share, download; engine hit-test → onLinkLongPressed → linkMenu
- fix(engine): the hit test's kind reads hit.type (the platform getter), not hit.result — the SDK has no such property
- fix(ui): the VisibilityOff import got glued onto the Tab line — restore the newline between them
- style(ui): restore the newline ktlint wants after SheetSectionLabel's opening brace
- feat(ui): Arc-style downloads mini pill — while a transfer runs, a floating pill rides the page's bottom-start corner (file name + percent, or 'N downloads'); tap jumps to Downloads; auto-hides when idle

## v1.0.219 — 28 November 2026

- feat(ui): the find bar answers '3/17' — WebView's FindListener reaches the bar through the engine listener; zero-match marks the field as error. Bookmarks and History gain case-insensitive title+url search with a clearable field and a 'No matches' empty state
- fix(engine): setFindListener carries a third isDoneCounting flag — gate the report on it so the bar never sees a partial count
- fix(browser): route onFindResult through RoomSessionListener.Callbacks — sessionCallbacks implements the app-level Callbacks interface, not EngineSessionListener, so the override compiled against nothing

## v1.0.220 — 28 November 2026

- feat(omnibox): live suggestions from the user's own past — bookmarks and history matching the typed query surface in a dropdown over the page; tap loads it and clears the field

## v1.0.221 — 29 November 2026

- feat(browser): read aloud — the page's text through the device TTS engine; sentence-bounded chunks make pause/resume deterministic, a '3/17'-style bar reports progress, and Page Actions gains the 'Read aloud' entry
- style(ui): Pause sorts before Person — ktlint's lexicographic import order
- style(ui): ktlint's ASCII order puts Password before Pause — swap them back

## v1.0.222 — 29 November 2026

- fix(browser): per-site desktop mode actually served — the toggle raced a stale snapshot (the just-flipped answer was re-applied OFF over the engine), never reloaded the page under the new identity, and the stored answer was ignored at engine birth; all four seams fixed, sheet label reads the stored answer, E2E walks the real toggle
- test(desktop): count requests per path — the UA map keeps only the last value, so 'count>1' on a map with one key never fired and the toggle test timed out against a pass that had actually landed

## v1.0.223 — 29 November 2026

- fix(browser): the tap-hold link menu served the wrong document — background open was a second foreground hijack, a linked picture opened the IMAGE instead of its anchor (hit-test extra is the src; the link resolves via requestFocusNodeHref), and 'copy anchor text' copied the URL wearing a label; image slot rides the facade, routing unit-tested, menu walked end-to-end on the emulator
- lint: drop the Link icon import the anchor-text row left behind

## v1.0.224 — 5 Desember 2026

- feat(ui): GNOME.org design language — Inter typography (variable font, 800-weight display), Adwaita default theme (GNOME blue #3584E4 + warm off-whites, both palettes), press-scale interaction vocabulary (scale 0.96 + slickease-style overshoot spring, no ripple) on sheet actions, tiles, stat tiles and recent rows, homepage hero at display weight with the site's triangle motif at 10.8% accent opacity, roomier bordered EmptyState; E2E: the Create-Profile scroll helper used a hardcoded y=700 swipe start, below the 320x640 CI emulator's screen — the swipe never moved, CTA below fold unreachable, three red full-suite runs (LinkContextMenu/Macro/PageAssistant share the signature); now viewport-relative
- a11y(device): every tap target reaches the 48dp minimum — color swatches and profile icon chips keep their visual size but grow the tap area via material3's minimumInteractiveComponentSize, omnibox suggestion rows and the downloads pill get heightIn(min = 48.dp); ktlint: the GNOME UI commit's imports (Path/SolidColor, pressScale, collectIsPressedAsState, R) violated the ASCII ordering rule in four files — ktlintFormat re-sorted them, the check that blocked release is green again

## v1.0.225 — 6 Desember 2026

- a11y(device): second 48dp tap-target sweep — the secondary screens stop undersizing themselves. The lesson of the first pass generalized here: material3's minimumInteractiveComponentSize only expands a node whose outer chain allows it, so chaining it AFTER an exact .size(40.dp) is a silent no-op — the three MainScreen profile-color swatches and the ThemeStudio color-picker swatches are reordered to mirror IconButton (min-size outermost, the 40dp visual inside, clickable wrapping the visuals inherits the expanded layer); the ThemeStudio custom-theme menu IconButton was capped by its own .size(40.dp) and a near miss landed on the card's OTHER action, so it is now a standalone 48dp circle; BrowserSettingsUi's RadioRow AND PresetRow (the latter the audit found beyond my list) measured ~36dp and stretch to 48 via heightIn before the clickable — RadioRow also backs the wallet account/network pickers, so one fix lifts five screens; the library download row's file name was the only Details trigger at ~24dp and the whole row is now a 48dp clickable like every other list row (file name and overflow keep their handlers); the wallet change-network row gets heightIn(48) and the recovery-phrase quiz cells grow their padding to reach 48dp. Bare FilterChips stay as-is: m3's Surface(onClick) already enforces the hit area under the 32dp visual

## v1.0.226 — 11 Desember 2026

- Chrome-parity UX: download notification opens in-app, undo closed tab, pull-to-refresh
- fix: import the engine package BrowserActivity now references (DownloadEngine.EXTRA_OPEN_DOWNLOADS) — CI caught the unresolved reference from the previous commit
- ktlint: drop the unused Intent import the trampoline carried (CI caught it)
- fix(e2e): the completed-collector read lateinit downloadEngine in the constructor — observeFlows() runs before initialize() assigns it, so every startup threw UninitializedPropertyAccessException and took the ':browser' process down (warmup could not launch the app; 18 classes red on the flake retry too). Moved beside the speeds collector in initialize(), the established after-assignment spot
- fix(e2e): the pull-to-refresh host starved the engine's WebView of its ViewTree owners — AndroidView injects lifecycle/viewmodel/savedstate owners into the SwipeRefreshLayout it returns, but the WebView is attached to an inner FrameLayout added by hand, and a WebView that reaches the window without a ViewTreeLifecycleOwner never starts a single navigation (E2E 48768598573: the mock server recorded NOTHING, every engine suite red while the ones attaching into a bare FrameLayout stayed green). The owners are now copied down into the FrameLayout before the first attach. Two companion fixes in the same block: the external swipe.isRefreshing = loading writes are gone (they fought the widget's own reset logic and could re-arm a spinner nobody could dismiss — the engine's LoadingBar already shows progress), and canChildScrollUp is delegated to the attached engine view via canScrollVertically(-1) (SwipeRefreshLayout would otherwise consult the never-scrolling FrameLayout and arm the gesture over every page scroll).
- fix: the ViewTree owner functions are top-level in androidx.lifecycle / androidx.savedstate with find* getters (verified against the 2.8.7 bytecode), not compose.ui.platform getView* — plus the scroll-up callback's child is nullable. Compilation fixes for the previous commit's intent
- fix(deps): declare lifecycle-runtime, lifecycle-viewmodel and savedstate-ktx explicitly — the ViewTree owner functions (setViewTreeLifecycleOwner / findViewTreeLifecycleOwner &c) live in those artifacts, and the implementation-scoped transitives from runtime-compose / viewmodel-compose never reached the compile classpath, so every fully-qualified call stayed Unresolved in CI (two red runs). Bytecode-verified against lifecycle-runtime-android 2.8.7 and lifecycle-viewmodel-android 2.8.7
- fix: call the ViewTree owner functions through imports — the top-level functions' @JvmName files collide with same-package class names, so the Kotlin resolver refused every fully-qualified form (two red runs); the import form is how androidx itself calls them. Same intent as the previous commit, now in compilable form
- fix: the ViewTree owner functions are View EXTENSIONS — the receiver is the SwipeRefreshLayout itself, so the explicit 'this' argument was one argument too many (run 798: 'Too many arguments'); the imports were already resolving, only the call shape was wrong
- ktlint: the lifecycle/savedstate imports were wedged into the middle of the compose block — lexicographic order puts androidx.lifecycle and androidx.savedstate AFTER all androidx.compose.* (CI 799: 'Imports must be ordered')
- fix(e2e): getChildAt(0) returned the SPINNER, not the engine frame — SwipeRefreshLayout's constructor calls createProgressView() which addView(mCircleView)s the circle BEFORE the factory adds the engine FrameLayout, so the frame is child 1 and the original cast 'getChildAt(0) as FrameLayout' threw ClassCastException inside the AndroidView update callback on every recomposition, killing the ':browser' activity before the engine could come up (runs 794-799: every engine suite red, mock server never saw a request, while suites attaching into their own bare FrameLayout stayed green). The frame is now located by TYPE, and scroll-up reachability looks one level below mTarget (the never-scrolling FrameLayout) at the engine view itself
- fix: the scroll-up callback's child is typed View, so childCount/getChildAt live on a ViewGroup cast — and the update block cannot return out of a lambda, so the missing-frame case is now a ?.also no-op (CI 801 compile errors, both in the new code)

## v1.0.227 — 11 Desember 2026

- feat(opencode): full opencode serve v2 integration — OpenCode Serve preset FIRST in the provider list (above OpenRouter), Basic auth (fixed user 'opencode', password = OPENCODE_PASSWORD), POST /api/session + /api/session/:id/prompt queueing, live SSE /api/event streaming (text + reasoning deltas, execution-end detection, sessionID from data OR the durable aggregateID — bare deltas carry none), Stop = POST /api/session/:id/interrupt, GET /api/model live model list, per-session model switch, and an automatic v1 fallback chain for older servers; password-labelled editor fields + v2-aware helper text; gateway + tests rewritten for the probe-first flow
- fix: the v2 model mapper produces String? (mapNotNull falls through the JSON's nullable id fallback) — filterNotNull before the blank filter (CI 803 compile error)
- fix: OpenCodeWire.messageBody takes a non-null model — the v1 fallback path passes model ?: '' (CI 804, the shifted 571:45)
- ktlint: blank line between the serverV2/lastModel declarations (CI 805 'Declarations ... should have an empty space between')
- ktlint: blank line BEFORE the commented declaration group, not inside it (CI 806 same 110:5 — the rule wants the comment separated from the preceding declarations)
- fix: opt-in ExperimentalCoroutinesApi on the three test classes using TestScheduler/UnconfinedTestDispatcher APIs (CI 807 — test compile phase unreachable before the gateway compile fix unblocked it; class-level @OptIn is the repo convention, cf. WalletEngineTest)
- fix: three test-layer bugs behind CI 808 — (1) ensureSession's 404-fallback rethrow leaked V1Fallback out of the v1 chain instead of falling through to it (straight-line control flow now); (2) the v2 happy-path mock was missing the per-session model-switch POST that maybeSwitchModel fires between create and prompt (every response shifted one slot → hang); (3) prompt-body assertion expected a literal the intro-bearing payload never contains. OllamaLocalTest's first-event window 60s→180s: documented starved-runner flake, exact signature seen in 808 while the hanging sibling tests stalled the shared executor; a healthy run lands the chunk in milliseconds, so discrimination is unchanged

## v1.0.228 — 11 Desember 2026

- feat: opencode chat parity — server sessions, agent picker, permission round-trip
- fix: padding(start, vertical) mixes two Modifier.padding overloads — none applies; spell it as start+top+bottom (CI 811 compileDebugKotlin)
- fix: transcript GET carries ?order=asc — the two new tests asserted the bare path (CI 812, expected/actual from the HTML report); OllamaLocal windows 180s/120s → 300s/300s: same documented starved-runner philosophy, still under the 600s chunk period so abort-vs-chunk ordering stays pinned

## v1.0.229 — 12 Desember 2026

- fix(engine): pull-to-refresh removed entirely — the swipe-down that fired Chromium's built-in PTR from the middle of the screen is killed at both the view (OVER_SCROLL_NEVER) and the renderer (document-start overscroll-behavior-y:contain pin, self-healing across SPA head rewrites, unscoped from SignInHostGuard because a scroll-chaining declaration carries no identity signal); refresh belongs to the reload icon alone, and the e2e proves a middle-of-screen pull, a top-of-page pull and a bottom-of-page pull all leave the server hit counter untouched while the icon's reload still lands

## v1.0.230 — 13 Desember 2026

- fix(browser): pull-to-refresh is gone for real this time, and the v1.0.229 guard stopped slowing every page down

## v1.0.232 — 29 Desember 2026

- fix(engine): tapping a color field no longer KILLS THE APP — Chromium's own color picker, the default action of the tap, segfaulted the whole process in libwebviewchromium on a windowless WebView (caught by the new color e2e, whose crash dump held the tapped color 0xff336699 in a register); the bridge now cancel_defaults the click it serves, so the app's own dialog is the only one that runs

- feat(engine,ui): the picker family is whole — `week` and `color` join the bridge (a week is served by the date dialog and answered in its own `YYYY-Www` wire form, which no Android dialog speaks natively; a color gets the app's own RGB dialog), a click's composed path is walked for the first input or select so neither a web component's host retargeting nor a color field's own internal swatch shadow tree can hide the field, and `showPicker()` is wrapped into the bridge for the six types so pages that open fields from their own buttons reach it too
- feat(engine,ui): `alert()` / `confirm()` / `prompt()` are answered — Chromium's JS modal is an Android dialog with the same windowless death as the date fields were, so every call was a silent nothing; the engine bridges the call, the browser's own activity shows the message, and every way out answers (an unanswered call leaves the page's script blocked forever)
- feat(engine,ui): `<select>` dropdowns are answered — Chromium's select popup is a dialog with the same windowless problem, so dropdowns were dead alongside the date fields; the options inventory travels to the app, a tap on an item chooses it, a `multiple` select gets checkboxes answered as the U+0000 join (that field's value is its options' selectedness, not a string), and disabled options keep the state the page left them in
- fix(ui): a `datetime-local` field's time dialog opens on the field's own `HH:mm`, not the wall clock — the whole `YYYY-MM-DDTHH:mm` is the field's value and the old parse never read the time out of it
- test(e2e): the field pickers have a UI suite at last — every type (date, month, week, time, datetime-local, color, select, select multiple) plus the three script dialogs, each driven by a real tap and asserted on the PAGE's own `input`/`change` events, because a dialog that shows without its answer reaching the field is the field report again; it runs in the push smoke gate, next to the flows it guards

## v1.0.231 — 29 Desember 2026

- fix(browser): four field-reported download/date bugs — exit-from-profile on open, dead date inputs, download-<millis> names, CSP-blocked blob reads
- style: blank line between deleteDownload and the trampoline route's comment (CI caught it)
- fix(engine): the ledger and the date picker reach providers before WebView 105 too — the document-start-only install kept all four fixes off every older WebView (the CI emulator's 83 among them), which is also what had turned the blob e2e red and, with it, blocked the fixes from ever shipping; the same script texts now also inject at the first progress tick, the commit and the finish, and the e2e exports from a click-time blob exactly the way the field reports' sites do
- test(e2e): the blob suite runs both scenarios on ONE session — the per-method WebView churn is the exact shape WebView 83's child-process launcher mishandles (the second session's renderer never connected, its page never loaded), and the late injections now log the installed mark per page for the next diagnosis
- test(e2e): a reachable engine counts as up on the ERROR surface too — a restored dead localhost tab boots the engine into "Site Unreachable", and the old homepage-or-omnibox acceptance read that healthy engine as down (CI 52444879111)
- fix(engine): the late injection splices the script INLINE instead of eval-ing a string — a CSP without 'unsafe-eval' refused the eval on exactly the strict pages the ledger exists to serve (CI 52466674120's own injection logs said "false" on the page under test and "true" on the document before it); same-origin iframes now get a script element carrying the text (an 'unsafe-inline' allowance) instead of w.eval
- test(e2e): the macro pick page relaunches itself once — a restored dead localhost tab can eat the whole 30 s budget before the pick page paints, and one fresh CLEAR_TASK start is what the flake retry would do anyway

## Catatan: tag di luar garis sejarah edisi ini

97 tag (v1.0.85 s.d. v1.0.181)
menunjuk commit sejarah edisi Gecko yang hanya tersimpan
sebagai objek paritas antar-edisi, bukan bagian garis
sejarah `main` edisi WebView; isinya tidak direkap di sini.

