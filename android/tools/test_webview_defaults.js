#!/usr/bin/env node
'use strict';

// The static proof of the out-of-the-box web-compatibility contract: what a
// fresh install sends and allows is decided in a handful of source lines, and
// this reads those lines and asserts what they say. Google sign-in's "This
// browser or app may not be secure" refusal reads exactly the two identity
// leaks those lines close -- the WebView markers in the user agent (stripped
// by UserAgents.webViewNeutralUserAgent since the video-site fix) and the
// X-Requested-With header the stock engine stamps on every request (suppressed
// by the empty origin allow-list in WebViewEngineSession). Around them: the
// compatibility defaults themselves (JavaScript on, third-party cookies and
// DOM storage on, no blocking shield on by default), the one-place popup
// gate, and the render-process-death report that keeps a renderer crash from
// killing the whole app.
//
// WHY STATIC: these are DEFAULTS, not behaviour under test conditions. A
// runtime proof would need a fresh profile and a WebView provider new enough
// to support the header opt-out before it could say anything the sources do
// not already say. The repo's own precedent is SettingsReachabilityTest,
// which reads Profile.kt as text the same way; this is that idea as plain
// Node so CI needs no Gradle to run it. Comments are stripped before any
// match, so a comment that merely MENTIONS an identifier can never satisfy a
// check, and every regex that must match is required to match, so a broken
// pattern fails loudly instead of passing silently.
//
// EDITION-AWARE: the GeckoView sibling carries this file byte-identical. The
// engine tree present decides which half of the parity is asserted -- the
// header opt-out, the popup gate and the render-gone recovery here; the
// ACCEPT_ALL cookie behaviour, the sign-in-critical pref chain (WebAuthn
// hidden, enterprise roots trusted, compat mixed content, every user-branch
// pref re-written at bind/configure so a stale value from an earlier install
// cannot outlive its default) and the DEFAULT-stays-engine-UA rule there --
// while the shared assertions (profile defaults, the UA sanitizer) run in
// both editions.
//
// One PASS line per check; exit non-zero the moment anything failed.

const fs = require('fs');
const path = require('path');

const HERE = __dirname;
const ANDROID = path.resolve(HERE, '..');
const REPO = path.resolve(ANDROID, '..');

const PROFILE_KT = path.join(
    ANDROID,
    'core/domain/src/main/kotlin/com/roombrowser/domain/model/Profile.kt');
const USER_AGENTS_KT = path.join(
    ANDROID,
    'core/domain/src/main/kotlin/com/roombrowser/domain/model/UserAgents.kt');
const WEBVIEW_SESSION_KT = path.join(
    ANDROID,
    'engine/src/main/kotlin/com/roombrowser/engine/webview/WebViewEngineSession.kt');
const PULL_TO_REFRESH_GUARD_KT = path.join(
    ANDROID,
    'engine/src/main/kotlin/com/roombrowser/engine/webview/PullToRefreshGuard.kt');
const DATE_TIME_PICKER_SCRIPT_KT = path.join(
    ANDROID,
    'engine/src/main/kotlin/com/roombrowser/engine/webview/DateTimePickerScript.kt');
const DOWNLOAD_LEDGER_KT = path.join(
    ANDROID,
    'engine/src/main/kotlin/com/roombrowser/engine/webview/DownloadLedger.kt');
const BLOB_READER_SCRIPT_KT = path.join(
    ANDROID,
    'engine/src/main/kotlin/com/roombrowser/engine/webview/BlobReaderScript.kt');
const DOWNLOAD_ENGINE_KT = path.join(
    ANDROID,
    'app/src/main/kotlin/com/roombrowser/browser/engine/DownloadEngine.kt');
const TRAMPOLINE_KT = path.join(
    ANDROID,
    'app/src/main/kotlin/com/roombrowser/browser/engine/DownloadOpenTrampolineActivity.kt');
const BROWSER_CONTENT_KT = path.join(
    ANDROID,
    'app/src/main/kotlin/com/roombrowser/browser/ui/BrowserContent.kt');
const GOOGLE_AUTH_NAVIGATION_KT = path.join(
    ANDROID,
    'engine/src/main/kotlin/com/roombrowser/engine/GoogleAuthNavigation.kt');
const GOOGLE_SIGN_IN_RECOVERY_KT = path.join(
    ANDROID,
    'engine/src/main/kotlin/com/roombrowser/engine/GoogleSignInRecovery.kt');
const PROBE_KT = path.join(
    ANDROID,
    'engine/src/main/kotlin/com/roombrowser/engine/webview/RequestedWithProbe.kt');
const REQUESTED_WITH_CLEANER_KT = path.join(
    ANDROID,
    'engine/src/main/kotlin/com/roombrowser/engine/webview/RequestedWithCleaner.kt');
const GECKO_HOST_KT = path.join(
    ANDROID,
    'engine/src/main/kotlin/com/roombrowser/engine/gecko/GeckoEngineHost.kt');
const GECKO_SESSION_KT = path.join(
    ANDROID,
    'engine/src/main/kotlin/com/roombrowser/engine/gecko/GeckoEngineSession.kt');
const VERSIONS_TOML = path.join(ANDROID, 'gradle', 'libs.versions.toml');
const CI_YML = path.join(REPO, '.github', 'workflows', 'ci.yml');

const IS_WEBVIEW = fs.existsSync(WEBVIEW_SESSION_KT);
const IS_GECKO = fs.existsSync(GECKO_HOST_KT);

const fixtures = [];

function fixture(name, fn) {
    fixtures.push({ name: name, fn: fn });
}

function check(ok, label, detail) {
    if (!ok) {
        throw new Error(label + (detail !== undefined ? ' -- ' + detail : ''));
    }
}

function read(p) {
    const text = fs.readFileSync(p, 'utf8');
    check(text.length > 0, 'read a non-empty ' + path.relative(REPO, p));
    return text;
}

// Comments out before matching: a comment that MENTIONS an identifier can
// never satisfy the assertion for it. Kotlin /* */ and // here; TOML/YAML #
// separately. String literals stay, because the sanitizer's replace()
// arguments ARE the assertion.
function stripKotlinComments(text) {
    return text
        .replace(/\/\*[\s\S]*?\*\//g, ' ')
        .replace(/\/\/[^\n]*/g, ' ');
}

function stripHashComments(text) {
    return text.replace(/#[^\n]*/g, ' ');
}

function matches(text, regex, label) {
    check(regex.test(text), label, 'no match for ' + regex);
}

// ---------- shared: both editions ----------

fixture('edition', function () {
    check(
        IS_WEBVIEW !== IS_GECKO,
        'exactly one engine edition is present',
        'webview=' + IS_WEBVIEW + ' gecko=' + IS_GECKO
    );
});

fixture('profile-compat-defaults', function () {
    const profile = stripKotlinComments(read(PROFILE_KT));
    matches(
        profile,
        /val\s+javascriptEnabled:\s*Boolean\s*=\s*true/,
        'JavaScript is enabled by default');
    ['blockAds', 'blockTrackers', 'blockCrossSiteTrackers', 'blockPopups', 'blockMalicious']
        .forEach(function (name) {
            matches(
                profile,
                new RegExp('val\\s+' + name + ':\\s*Boolean\\s*=\\s*false'),
                name + ' is off by default (compatibility-first shields)');
        });
    matches(
        profile,
        /val\s+httpsUpgrade:\s*Boolean\s*=\s*false/,
        'httpsUpgrade is default-off (2026-10: captive portals and plain-http LAN endpoints); still available per profile');
    matches(
        profile,
        /val\s+blockThirdPartyCookies:\s*Boolean\s*=\s*false/,
        'third-party cookies are allowed by default (logins and embeds need them)');
    matches(
        profile,
        /val\s+blockMixedContent:\s*Boolean\s*=\s*false/,
        'mixed content runs in compatibility mode by default');
    matches(
        profile,
        /val\s+uaMode:\s*UaMode\s*=\s*UaMode\.DEFAULT/,
        'the default UA mode is DEFAULT (the engine UA, neutralized)');
    matches(
        profile,
        /val\s+desktopModeDefault:\s*Boolean\s*=\s*false/,
        'desktop mode is off by default');
});

fixture('ua-sanitizer', function () {
    const uas = stripKotlinComments(read(USER_AGENTS_KT));
    matches(
        uas,
        /fun\s+webViewNeutralUserAgent\(/,
        'the neutralizer exists');
    matches(
        uas,
        /\.replace\(";\s*wv\)",\s*"\)"\)/,
        'the `; wv)` platform token is stripped');
    matches(
        uas,
        /\.replace\("Version\/4\.0\s*",\s*""\)/,
        'the `Version/4.0` product token is stripped');
    matches(
        uas,
        /UaMode\.DEFAULT\s*->\s*null/,
        'DEFAULT mode resolves to the engine UA (null override)');
});

fixture('ci-runs-this-proof', function () {
    const ci = stripHashComments(read(CI_YML));
    matches(
        ci,
        /node\s+tools\/test_webview_defaults\.js/,
        'the quality job runs this proof on every push');
});

// ---------- WebView edition ----------

if (IS_WEBVIEW) {
    fixture('webview-requested-with-optout', function () {
        const session = stripKotlinComments(read(WEBVIEW_SESSION_KT));
        matches(
            session,
            /^import\s+androidx\.webkit\.WebSettingsCompat$/m,
            'WebSettingsCompat is imported');
        matches(
            session,
            /WebViewFeature\.REQUESTED_WITH_HEADER_ALLOW_LIST/,
            'the allow-list feature is named');
        const guard = session.indexOf(
            'WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)');
        check(
            guard >= 0,
            'the header opt-out is guarded by its feature check');
        const call = session.indexOf(
            'WebSettingsCompat.setRequestedWithHeaderOriginAllowList(');
        check(
            call > guard,
            'the header opt-out call sits inside its guard');
        matches(
            session,
            /emptySet<String>\(\)/,
            'the allow-list is EMPTY (no origin may receive the header)');
    });

    // THE LEVER THAT WORKS. The allow-list call above is an empty method body
    // on a current provider, so the main document Google's refusal reads is
    // kept by the loadUrl additional-headers override instead -- the one
    // mechanism the provider has honoured on every version since 71 -- and
    // page-started navigations into the sign-in hosts are re-issued the same
    // way in shouldOverrideUrlLoading. The VALUE is per-URL now: the empty
    // override was refused like the raw stamp was, while the bare wrapper
    // that signs in stamps everything with a shipped browser's package -- so
    // inside a Google context the value is Chrome's applicationId, and
    // outside it the empty override stands. These checks pin that mechanism
    // at every load site: one missing override is one stamped main-frame
    // request to accounts.google.com.
    fixture('webview-identity-headers', function () {
        const session = stripKotlinComments(read(WEBVIEW_SESSION_KT));
        matches(
            session,
            /private fun identityHeadersFor\(url: String\): Map<String, String> =/,
            'the identity headers are resolved per navigation url');
        matches(
            session,
            /mapOf\("X-Requested-With" to GoogleAuthNavigation\.identityHeaderValueFor\(url\)\)/,
            'the identity header value comes from the shared Google policy, never a local literal');
        matches(
            session,
            /webView\.loadUrl\(uri, identityHeadersFor\(uri\)\)/,
            'loadUri issues every app-initiated load with the per-url identity headers');
        matches(
            session,
            /view\.loadUrl\(url, identityHeadersFor\(url\)\)/,
            'the sign-in re-issue loads with the per-url identity headers');
        matches(
            session,
            /view\.loadUrl\(decision\.url, identityHeadersFor\(decision\.url\)\)/,
            'the HTTPS-upgrade LoadDifferent answer loads with the per-url identity headers');
        matches(
            session,
            /RequestedWithCleaner\.shouldClean\(request, mainFrameUrl\)/,
            'the pre-emptive cleaner widens sub-resource scope by the live page url');
        matches(
            session,
            /RequestedWithProbe\.record\(request\.requestHeaders, request\.isForMainFrame\)/,
            'the probe records main-frame sightings separately');
        matches(
            session,
            /GoogleAuthNavigation\.shouldReissueWithIdentityHeaders\(/,
            'page-started sign-in navigations ask the re-issue policy');
        matches(
            session,
            /temp\.settings\.userAgentString = view\.settings\.userAgentString/,
            'the popup transport presents the session identity, not the stock engine');

        const nav = stripKotlinComments(read(GOOGLE_AUTH_NAVIGATION_KT));
        matches(
            nav,
            /const val CHROME_STAMP = "com\.android\.chrome"/,
            'the Google-context stamp is Chrome\'s real Android applicationId');
        matches(
            nav,
            /fun identityHeaderValueFor\(url: String\): String =\s*\n\s*if \(googleContext\(url\)\) CHROME_STAMP else ""/,
            'Google contexts stamp Chrome; everywhere else the empty override stands');
        matches(
            nav,
            /fun googleContext\(url: String\): Boolean =\s*\n\s*isSignInTarget\(url\) \|\| isGoogleOwnedHost\(url\)/,
            'the Chrome-stamp scope is the sign-in hosts plus everything Google-owned');
        matches(
            nav,
            /"accounts\.google\.com",\s*\n\s*"accounts\.youtube\.com",\s*\n\s*"myaccount\.google\.com",/,
            'the sign-in host list is the three surfaces a user reaches by clicking');
        matches(
            nav,
            /host\.lowercase\(\)\.takeIf \{ it\.isNotEmpty\(\) \}/,
            'the host match is exact and lower-cased, never a suffix match');
        matches(
            nav,
            /method\.equals\("GET", ignoreCase = true\)/,
            'only GET navigations are re-issued (a POST re-issued as GET would lose its payload)');
        matches(
            nav,
            /nowMs - lastReissuedAtMs < GUARD_WINDOW_MS/,
            'the guard window recognises the re-issue echo so the navigation terminates');

        const cleaner = stripKotlinComments(read(REQUESTED_WITH_CLEANER_KT));
        matches(
            cleaner,
            /rebuilt\[name\] = GoogleAuthNavigation\.CHROME_STAMP/,
            'the re-issued request REWRITES the stamp to Chrome, it does not drop it');
        matches(
            cleaner,
            /return pageUrl != null && GoogleAuthNavigation\.isGoogleOwnedHost\(pageUrl\)/,
            'the cleaner\'s widened sub-resource scope is bounded by Google-owned pages');

        const probe = stripKotlinComments(read(PROBE_KT));
        matches(
            probe,
            /fun sawMainFramePresent\(\): Boolean/,
            'the probe exposes the main-frame sighting the diagnostics screen answers from');
    });

    // THE MALFORMED-400 ANSWER. Google's "400. That's an error ... malformed.
    // It should not be retried." page is the front end rejecting the REQUEST
    // -- not a browser grading -- and on a device where Chrome signs in fine
    // the request-specific thing this app carries is its cookie jar. The
    // session watches for the main-frame 400 on Google-owned hosts, the shared
    // policy decides (one shot per attempt), the session erases the
    // Google-owned jar and reloads sign-in. The cleaner's Set-Cookie feedback
    // re-joins Java's comma-split fragments first, because feeding fragments
    // verbatim was itself the jar-poisoning mechanism.
    fixture('webview-malformed-400-recovery', function () {
        const session = stripKotlinComments(read(WEBVIEW_SESSION_KT));
        matches(
            session,
            /override\s+fun\s+onReceivedHttpError\(/,
            'the session observes HTTP status errors');
        matches(
            session,
            /errorResponse\.statusCode != 400/,
            'only the malformed-400 status reaches the recovery');
        matches(
            session,
            /GoogleAuthNavigation\.googleContext\(url\)/,
            'the 400 answer fires only inside a Google context');
        matches(
            session,
            /GoogleSignInRecovery\.onMalformed400\(/,
            'the 400 answer is decided by the shared policy, not a local rule');
        matches(
            session,
            /clearGoogleOwnedCookieJar\(\)/,
            'the 400 answer erases the Google-owned jar before reloading');
        const recovery = stripKotlinComments(read(GOOGLE_SIGN_IN_RECOVERY_KT));
        matches(
            recovery,
            /fun onMalformed400\(state: State, nowMs: Long\): Action/,
            'the malformed-400 rung lives in the shared recovery policy');
        matches(
            recovery,
            /val GOOGLE_COOKIE_CLEAR_HOSTS: Set<String>/,
            'the erase set is the shared Google-owned host list');
        matches(
            recovery,
            /state\.malformedRecovered/,
            'the 400 answer is one shot per attempt');
        const cleaner = stripKotlinComments(read(REQUESTED_WITH_CLEANER_KT));
        matches(
            cleaner,
            /mergeSetCookieFragments\(/,
            'Set-Cookie fragments are re-joined before they reach the jar');
    });

    fixture('webview-window-policy', function () {
        const session = stripKotlinComments(read(WEBVIEW_SESSION_KT));
        matches(
            session,
            /javaScriptCanOpenWindowsAutomatically\s*=\s*true/,
            'window.open reaches the app popup gate, not an engine-level swallow');
    });

    fixture('webview-storage-cookies-windows', function () {
        const session = stripKotlinComments(read(WEBVIEW_SESSION_KT));
        matches(
            session,
            /domStorageEnabled\s*=\s*true/,
            'DOM storage is on');
        matches(
            session,
            /setSupportMultipleWindows\(true\)/,
            'multi-window support is on (target=_blank and popups arrive as decisions)');
        matches(
            session,
            /setAcceptThirdPartyCookies\(webView,\s*!settings\.blockThirdPartyCookies\)/,
            'third-party cookies follow the profile setting (allowed by default)');
        matches(
            session,
            /MIXED_CONTENT_COMPATIBILITY_MODE/,
            'mixed content compatibility mode is the default branch');
    });

    // THE GESTURE THAT NEVER REFRESHES (v1.0.229). Chromium's built-in
    // pull-to-refresh was firing from the MIDDLE of the screen -- a swipe
    // down lost the user's page -- and the owner's decision is that the
    // gesture is gone entirely: refresh belongs to the reload icon. The kill
    // is two independent mechanisms, and this proof pins both at their
    // source lines: the view-side OVER_SCROLL_NEVER that removes the
    // overscroll pathway, and the document-start PullToRefreshGuard whose
    // CSS containment is what Chromium's own PTR is specified to respect
    // (developer.chrome.com/blog/overscroll-behavior: `contain` disables the
    // pull-to-refresh action). A WebView too old for document-start scripts
    // keeps the view-side kill alone, so both halves are asserted, not one.
    fixture('webview-pull-to-refresh-removed', function () {
        const session = stripKotlinComments(read(WEBVIEW_SESSION_KT));
        matches(
            session,
            /webView\.overScrollMode\s*=\s*View\.OVER_SCROLL_NEVER/,
            'the view-side kill: overscroll never leaves a gesture pathway');
        matches(
            session,
            /installPullToRefreshGuard\(\)/,
            'the renderer-side guard is installed from init');
        matches(
            session,
            /ptrGuardHandler\s*=\s*null/,
            'the guard handle is released with the session');
        const guardKt = stripKotlinComments(read(PULL_TO_REFRESH_GUARD_KT));
        matches(
            guardKt,
            /overscroll-behavior-y:\s*contain\s*!important/,
            'the guard pins the containment value that disables Chromium PTR');
        matches(
            guardKt,
            /if \(window\.__rbNoPtr\) return;/,
            'the guard is idempotent across document-start runs');
        matches(
            guardKt,
            /MutationObserver/,
            'the guard re-asserts itself when a SPA rewrites its head');
        // THE v1.0.230 PERFORMANCE PIN (the "berat dan lambat" regression):
        // the v1.0.229 script observed the whole document (`subtree: true`)
        // and appended a fresh <style> per callback -- an append is itself a
        // mutation, so the observer fed itself and every dynamic page stacked
        // hundreds of style elements while the main thread did mutation
        // bookkeeping. The observe options must carry childList WITHOUT
        // subtree, and the whole-document form may never come back.
        check(
            guardKt.indexOf('subtree: true') === -1,
            'the guard observer is head-children-only: the whole-document watch that made every dynamic page slow is gone');
        // The pin is one TAGGED style per document: a re-run that finds the
        // tag appends nothing, so no code path can stack style elements.
        matches(
            guardKt,
            /style\.setAttribute\(TAG, 'a'\)/,
            'the guard styles its pin with the idempotency tag');
        matches(
            guardKt,
            /observer\.disconnect\(\)/,
            'the observer retires once the pin is confirmed, instead of firing for the document life');
        // THE v1.0.230 APP-HALF PIN: the dd78cdd-era EngineViewHost wrapped
        // the engine in a SwipeRefreshLayout -- the app-level PTR the owner
        // reported STILL ALIVE in v1.0.229, because the engine-side kill
        // could not reach a wrapper ABOVE the WebView. The app's browser
        // content may not name the widget at all: any re-introduction is the
        // banned gesture coming back, whatever the engine does.
        const content = stripKotlinComments(read(BROWSER_CONTENT_KT));
        check(
            content.indexOf('SwipeRefreshLayout') === -1,
            'the app hosts the engine in a bare container: no SwipeRefreshLayout anywhere in the browser content');
        // No bridge, no page-visible global beyond the marker: the guard is
        // behavioural plumbing, not an identity signal -- which is also why
        // it is NOT wrapped in SignInHostGuard and must hold on Google hosts
        // as well (the wrapper would be wrong here, not merely unnecessary).
        check(
            guardKt.indexOf('SignInHostGuard.wrap') === -1,
            'the PTR guard is not host-scoped: it pins Google pages too');
    });

    fixture('webview-date-time-picker-bridged', function () {
        const session = stripKotlinComments(read(WEBVIEW_SESSION_KT));
        // The engine cannot show Chromium's date dialog (its WebViews hold
        // no window a dialog can attach to), so the tap is bridged to the
        // app: the page-side script reports the activation, the app shows
        // a native picker. All three halves must be wired or a date field
        // is a field that does nothing when tapped.
        matches(
            session,
            /addJavascriptInterface\(datePickerBridge, DateTimePickerScript\.INTERFACE\)/,
            'the date pick bridge is registered as a page interface');
        matches(
            session,
            /installDatePickerScript\(\)/,
            'the activation script is installed at document start');
        matches(
            session,
            /onDateTimePickRequest\(/,
            'the activation reaches the app layer through the facade');
        const script = stripKotlinComments(read(DATE_TIME_PICKER_SCRIPT_KT));
        matches(
            script,
            /t === 'date' \|\| t === 'time' \|\| t === 'month' \|\| t === 'week' \|\|/,
            'the six dialog-servable input types are answered — week and color joined the family in v1.0.232');
        matches(
            script,
            /t === 'datetime-local' \|\| t === 'color'/,
            'the six dialog-servable input types are answered — week and color joined the family in v1.0.232');
        matches(
            script,
            /e\.composedPath \? e\.composedPath\(\) : \[\]/,
            'the composed path is walked — a shadow-tree click (a web component host, a color field\'s own swatch) still names the field');
        matches(
            script,
            /if \(took\) e\.preventDefault\(\);/,
            'a taken activation cancels the click\'s default — Chromium\'s own color picker segfaults the whole app here');
        matches(
            script,
            /proto\.showPicker = function \(\)/,
            'showPicker() is routed into the bridge for the six types');
        matches(
            script,
            /desc\.set\.call\(field, value\)/,
            'the answer is written through the prototype value setter');
        matches(
            script,
            /new Event\('input', \{ bubbles: true \}\)/,
            'the answer fires the input event pages listen for');
        matches(
            session,
            /fun pickSelect\(/,
            'the dropdown bridge is registered as a page interface');
        matches(
            script,
            /function activateSelect\(el\)/,
            'a select dropdown is bridged with its own options inventory');
        matches(
            session,
            /onSelectPickRequest\(/,
            'the dropdown activation reaches the app layer through the facade');
    });

    fixture('webview-js-dialogs-bridged', function () {
        // alert()/confirm()/prompt() and the date fields share one death:
        // Chromium's JS modal is an Android dialog that needs the WebView
        // host's window, and this engine's WebViews hold none — so every
        // alert a page raised was a silent nothing that left its script
        // blocked. The bridge routes the three flavors out to the app,
        // which owns an activity and a window to hang its own dialog from.
        const session = stripKotlinComments(read(WEBVIEW_SESSION_KT));
        matches(
            session,
            /override fun onJsAlert\(/,
            'alert() is bridged out of the windowless engine');
        matches(
            session,
            /override fun onJsConfirm\(/,
            'confirm() is bridged out of the windowless engine');
        matches(
            session,
            /override fun onJsPrompt\(/,
            'prompt() is bridged out of the windowless engine');
    });

    fixture('webview-download-ledger', function () {
        const session = stripKotlinComments(read(WEBVIEW_SESSION_KT));
        matches(
            session,
            /installDownloadLedger\(\)/,
            'the download ledger is installed at document start');
        const ledger = stripKotlinComments(read(DOWNLOAD_LEDGER_KT));
        matches(
            ledger,
            /URL\.createObjectURL = function \(obj\) \{/,
            'the ledger wraps createObjectURL and keeps the blob itself');
        matches(
            ledger,
            /origCreate\.call\(URL, obj\)/,
            'the wrap calls straight through to the original');
        matches(
            ledger,
            /closest\('a\[download\]'\)/,
            'the anchor name is captured at click time');
        // THE READ: the ledger's copy first, fetch only as the fallback --
        // fetch(blob:) is what a strict connect-src refuses.
        const reader = stripKotlinComments(read(BLOB_READER_SCRIPT_KT));
        const ledgerAt = reader.indexOf('blobs[URL_]');
        const fetchAt = reader.indexOf('fetch(URL_)');
        check(
            ledgerAt !== -1 && fetchAt !== -1 && ledgerAt < fetchAt,
            'the reader takes the ledger blob before any fetch');
        check(
            reader.indexOf('atob(payload)') !== -1,
            'a data: URL decodes itself when fetch is refused');
        // THE EXIT-PROFILE FIX: the file handler stacks on the browser's
        // task (activity context, no new-task flag), so backing out of the
        // viewer returns to the profile. The trampoline passes itself.
        const engine = stripKotlinComments(read(DOWNLOAD_ENGINE_KT));
        check(
            engine.indexOf('Intent.FLAG_ACTIVITY_NEW_TASK or') === -1 &&
                /activity\.startActivity\(launch\)/.test(engine),
            'the file handler starts on the activity, not a new task');
        const trampoline = stripKotlinComments(read(TRAMPOLINE_KT));
        check(
            trampoline.indexOf('engine.open(id, this)') !== -1,
            'the trampoline hands the engine its own activity');
    });

    fixture('webview-render-process-recovery', function () {
        const session = stripKotlinComments(read(WEBVIEW_SESSION_KT));
        matches(
            session,
            /override\s+fun\s+onRenderProcessGone\(/,
            'the render-process-death callback is implemented');
        matches(
            session,
            /detail:\s*RenderProcessGoneDetail/,
            'the callback takes the platform detail');
        matches(
            session,
            /detail\.didCrash\(\)/,
            'the crash flag reaches the report');
        matches(
            session,
            /renderer process gone/,
            'the report says what happened');
    });

    fixture('webkit-header-api-version', function () {
        const toml = stripHashComments(read(VERSIONS_TOML));
        const m = toml.match(/^webkit\s*=\s*"(\d+)\.(\d+)(?:\.(\d+))?"/m);
        check(
            m !== null,
            'the webkit version is pinned in libs.versions.toml');
        const parts = [
            parseInt(m[1], 10),
            parseInt(m[2], 10),
            parseInt(m[3] === undefined ? '0' : m[3], 10)
        ];
        check(
            parts[0] > 1 || (parts[0] === 1 && parts[1] >= 8),
            'androidx.webkit stays in the generation the header opt-out needs',
            'found ' + parts.join('.'));
    });
}

// ---------- GeckoView edition ----------

if (IS_GECKO) {
    fixture('gecko-cookie-parity', function () {
        const host = stripKotlinComments(read(GECKO_HOST_KT));
        matches(
            host,
            /CookieBehavior\.ACCEPT_ALL/,
            'cookies are accepted (third-party included) unless the profile blocks them');
        matches(
            host,
            /setCookieBehaviorPrivateMode\(/,
            'the private-mode jar follows the same behaviour');
    });

    // The sign-in chain: every pref a modern login flow depends on, asserted
    // at the SOURCE LINES that decide it. Two of them are user-branch writes
    // that PERSIST into the Gecko profile, so the assertion is not just "the
    // pref exists" but "it is re-written on every bind" -- a value a previous
    // release wrote must not outlive the default this code depends on.
    fixture('gecko-signin-prefs', function () {
        const host = stripKotlinComments(read(GECKO_HOST_KT));
        // WebAuthn stays hidden: an assertion that can never be serviced
        // hangs a passkey sign-in on a promise nothing settles, so the API is
        // removed from the pages rather than left to fail. NEVER re-enable.
        matches(
            host,
            /WEBAUTHN_PREF\s*=\s*"security\.webauth\.webauthn"/,
            'the WebAuthn master switch is named');
        matches(
            host,
            /setGeckoPref\(\s*WEBAUTHN_PREF,\s*false,/,
            'WebAuthn is written OFF, on the user branch');
        matches(
            host,
            /hideWebAuthn\(\)\s+trustEnterpriseRoots\(\)/,
            'WebAuthn-hide and enterprise roots are re-asserted together on every bind');
        // Enterprise roots: the user-installed CAs are this edition's whole
        // equivalent of the sibling's networkSecurityConfig (GeckoView does
        // not read that XML), and the only non-bypass way to say "I trust
        // this network".
        matches(
            host,
            /ENTERPRISE_ROOTS_PREF\s*=\s*"security\.enterprise_roots\.enabled"/,
            'the enterprise-roots pref is named');
        matches(
            host,
            /setGeckoPref\(\s*ENTERPRISE_ROOTS_PREF,\s*true,/,
            'user-installed CAs are trusted, on the user branch');
        // Mixed content in compatibility mode: the pref is written from the
        // profile's own setting on every configure (session creation
        // included), so a stale persisted value cannot survive the first
        // session. The shared profile fixture pins the default (false).
        matches(
            host,
            /MIXED_CONTENT_PREF\s*=\s*"security\.mixed_content\.block_display_content"/,
            'the mixed-content pref is the passive/display one (active is engine-blocked)');
        matches(
            host,
            /setGeckoPref\(\s*MIXED_CONTENT_PREF,/,
            'the mixed-content pref is written through the pref controller');
        matches(
            host,
            /applyMixedContentBlocking\(profile\.settings\.blockMixedContent\)/,
            'the mixed-content write follows the profile setting, re-asserted per configure');
        // The configure-time half of the chain: the runtime-wide settings are
        // re-applied on every configure, never assumed from a prior install.
        matches(
            host,
            /applyEngineWideSettings\(profile\)/,
            'cookie + mixed-content defaults are re-asserted on every configure');
    });

    // DEFAULT mode stays the engine's own UA; the override fires only when a
    // profile chose an identity. This is the Gecko half of the sibling's UA
    // neutralization -- structural here (the engine UA is Firefox mobile, no
    // WebView markers, no X-Requested-With) rather than stripped.
    fixture('gecko-ua-default-is-engine', function () {
        const session = stripKotlinComments(read(GECKO_SESSION_KT));
        matches(
            session,
            /USER_AGENT_MODE_MOBILE/,
            'a non-desktop session runs in the engine\'s mobile UA mode');
        matches(
            session,
            /UserAgents\.effectiveUserAgent\(profile\.settings\)\?\.let\s*\{\s*builder\.userAgentOverride\(it\)\s*\}/,
            'the override is set only when a profile actually names an identity');
        matches(
            session,
            /setUserAgentOverride\(UserAgents\.effectiveUserAgent\(profile\.settings\)\)/,
            'a configure back to DEFAULT passes the null override, which resets to the engine UA');
    });
}

// ---------- runner ----------

async function main() {
    const edition = IS_WEBVIEW ? 'webview' : 'gecko';
    process.stderr.write(
        'room-webview-defaults: ' + fixtures.length + ' checks, edition ' + edition +
        ', repo ' + REPO + '\n'
    );
    let failed = 0;
    for (const item of fixtures) {
        try {
            await item.fn();
            process.stdout.write('PASS ' + item.name + '\n');
        } catch (err) {
            failed += 1;
            process.stdout.write('FAIL ' + item.name + '\n');
            process.stderr.write(
                '  ' + item.name + ': ' +
                (err && err.message ? err.message : String(err)) + '\n'
            );
        }
    }
    const summary = failed === 0
        ? 'all ' + fixtures.length + ' checks passed'
        : failed + ' of ' + fixtures.length + ' checks failed';
    process.stdout.write((failed === 0 ? 'PASS ' : 'FAIL ') + summary + '\n');
    process.exit(failed === 0 ? 0 : 1);
}

main().catch(function (err) {
    process.stderr.write(
        'room-webview-defaults: ' +
        (err && err.message ? err.message : String(err)) + '\n'
    );
    process.exit(1);
});
