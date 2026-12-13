package com.roombrowser.engine.webview

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * What the pull-to-refresh guard pins on every document, and the shape of the
 * pin (user mandate, v1.0.229: the gesture never refreshes).
 *
 * The guard is a Kotlin string a document-start pass carries into every page
 * the engine shows -- there is no compiler between the constant and the
 * behaviour the user asked for, so the contract is pinned here as text, the
 * same way [WebViewDevToolsTest] pins the console patch. The tests read as
 * the user's complaint and its resolution: a swipe down must never travel
 * Chromium's pull-to-refresh path, from any screen position, on any host.
 */
class PullToRefreshGuardTest {

    @Test
    fun the_guard_pins_the_containment_that_disables_chromiums_pull_to_refresh() {
        // `contain` is the value Chromium's own PTR is specified to respect
        // (developer.chrome.com/blog/overscroll-behavior): scroll chaining
        // stops, the pull-to-refresh action is disabled, the overscroll glow
        // -- the scroll affordance the user keeps -- stays.
        assertThat(PullToRefreshGuard.SCRIPT)
            .contains("overscroll-behavior-y: contain")
        // `none` would ALSO suppress the glow: a stronger kill than the
        // mandate asked for, so it must not appear anywhere in the pin.
        assertThat(PullToRefreshGuard.SCRIPT)
            .doesNotContain("overscroll-behavior-y: none")
        // The pin is `!important`, or a page's own `!important` rule beats it.
        assertThat(PullToRefreshGuard.SCRIPT).contains("!important")
    }

    @Test
    fun the_guard_pins_the_viewport_scrollers_the_chromium_gesture_reads() {
        // Chromium's PTR watches the DOCUMENT's overscroll, so the rule must
        // sit on the two viewport scrollers a document can have. A rule on
        // any other selector alone leaves the main scroller chain-armed.
        assertThat(PullToRefreshGuard.SCRIPT).contains("html, body")
    }

    @Test
    fun the_guard_is_idempotent_across_every_document_start_run() {
        // A document-start script can be handed the same document twice (an
        // SPA that re-runs its own bootstrap), and the guard must not stack a
        // second style element per run. The marker is the page-world flag the
        // script checks first; the session installs it at document start, so
        // the flag exists before any second execution can arrive.
        assertThat(PullToRefreshGuard.SCRIPT).contains("window.__rbNoPtr")
        assertThat(PullToRefreshGuard.SCRIPT).contains("if (window.__rbNoPtr) return;")
    }

    @Test
    fun the_guard_reasserts_itself_when_a_page_rewrites_its_head() {
        // SPA frameworks re-render <head> on route change, dropping the
        // style element the guard installed. The MutationObserver is the
        // self-healing half: a rewritten head gets the rule re-pinned, or the
        // pull-to-refresh the user banned re-arms one route into the session.
        assertThat(PullToRefreshGuard.SCRIPT).contains("MutationObserver")
        // HEAD-CHILDREN-ONLY: `subtree: true` is the v1.0.229 bug the owner
        // paid for in every page load. Watching the whole document meant a
        // callback per body mutation, and the v1.0.229 callback APPENDED a
        // fresh <style> -- an append is itself a mutation, so the observer
        // fed itself and every dynamic page stacked hundreds of style
        // elements. The observe options must carry childList WITHOUT
        // subtree, and nothing may re-introduce the subtree form.
        assertThat(PullToRefreshGuard.SCRIPT)
            .contains("childList: true }")
        assertThat(PullToRefreshGuard.SCRIPT)
            .doesNotContain("subtree: true")
    }

    @Test
    fun the_guard_can_never_stack_style_elements_the_loop_is_dead() {
        // THE v1.0.230 REGRESSION PIN (the "berat dan lambat" bug). Two
        // independent locks make the append-mutation feedback loop
        // impossible: (1) the pin function is IDEMPOTENT -- it probes for a
        // tagged style first and returns before creating anything, so a
        // re-entry appends nothing; (2) the observer callback DISCONNECTS
        // itself the moment the tagged style is confirmed present, so even a
        // noisy page ends with the observer gone, not the observer firing
        // forever. Both must hold, or the next refactor re-arms the loop.
        assertThat(PullToRefreshGuard.SCRIPT)
            .contains("head.querySelector('style[' + TAG + ']')")
        assertThat(PullToRefreshGuard.SCRIPT)
            .contains("style.setAttribute(TAG, 'a')")
        assertThat(PullToRefreshGuard.SCRIPT).contains("observer.disconnect()")
        // The TAG constant is the idempotency key, and the constant beside
        // PINNED_VALUE is the one future callers read -- they must agree.
        assertThat(PullToRefreshGuard.SCRIPT).contains(PullToRefreshGuard.STYLE_TAG)
    }

    @Test
    fun the_guard_walks_no_frames_the_document_start_pass_already_did() {
        // v1.0.229 walked window.frames and pinned every same-process child
        // from the top document. WebViewCompat registers this script for
        // `setOf("*")`, so every iframe runs it as its own document-start
        // pass: the walk was pure duplicated work on every frame-bearing
        // page, and it is gone.
        assertThat(PullToRefreshGuard.SCRIPT).doesNotContain("frames")
        assertThat(PullToRefreshGuard.SCRIPT).doesNotContain("pinAll")
    }

    @Test
    fun the_guard_defines_no_page_visible_global_beyond_its_marker() {
        // The script's only residue is the style element. It must not define a
        // window member a page could detect or fight -- no bridge, no
        // addJavascriptInterface target, nothing that phones home. The marker
        // itself is a boolean flag under the app's own double-underscore
        // namespace, the same convention the console patch uses.
        assertThat(PullToRefreshGuard.SCRIPT).doesNotContain("addJavascriptInterface")
        assertThat(PullToRefreshGuard.SCRIPT).doesNotContain("RoomConsole")
        assertThat(PullToRefreshGuard.SCRIPT).doesNotContain("RoomVault")
        assertThat(PullToRefreshGuard.SCRIPT).doesNotContain("RoomWallet")
    }

    @Test
    fun the_pinned_value_constant_stays_in_sync_with_the_script() {
        // PINNED_VALUE is the one-word answer tests and future callers read
        // instead of re-matching the raw script text. If the script's pin
        // changes, the constant must follow it the same commit, or callers
        // assert a value the engine no longer ships.
        assertThat(PullToRefreshGuard.SCRIPT).contains(PullToRefreshGuard.PINNED_VALUE)
    }

    @Test
    fun the_guard_is_an_iife_that_leaves_no_top_level_bindings() {
        // trimIndent leaves the first line blank; the assertions run on the
        // trimmed text the same way the delivered script is read.
        val script = PullToRefreshGuard.SCRIPT.trim()
        // The script runs at document start on every host -- including the
        // Google hosts the app's other scripts are kept OUT of -- so it must
        // not leak a top-level declaration into the page's global scope. The
        // wrapper is the same self-contained IIFE frame the console patch
        // and the vault script already use.
        assertThat(script).startsWith("(function () {")
        assertThat(script).endsWith("})();")
        // The IIFE must close as many times as it opens, or the document-start
        // pass delivers a syntax error to every page instead of the pin.
        assertThat(script.count { it == '{' })
            .isEqualTo(script.count { it == '}' })
    }
}
