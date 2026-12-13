package com.roombrowser.engine.webview

/**
 * The pull-to-refresh KILLER, page-side half: a document-start script that
 * pins `overscroll-behavior-y` on every document this engine shows.
 *
 * WHY THIS EXISTS (user mandate, v1.0.229/v1.0.230). The engine's own
 * Chromium implements a built-in pull-to-refresh, and its gesture
 * recognition leaks -- a swipe down fired it from the middle of a page, a
 * fling that reached the top fired it, an inner scroller's overscroll fired
 * it. The owner's decision is that the gesture NEVER refreshes: refresh
 * belongs to the reload icon (bottom bar, Page Actions), so the engine pins
 * BOTH kill mechanisms -- this script (the renderer half) and
 * `overScrollMode = OVER_SCROLL_NEVER` on the view (the compositor half,
 * set in WebViewEngineSession's init). A WebView too old for
 * document-start scripts keeps the view-mode half alone.
 *
 * THE MECHANISM is the CSS property Chromium's own PTR is specified to
 * respect: `overscroll-behavior-y: contain` on the document's scrollers
 * disables the pull-to-refresh action while keeping ordinary scrolling and
 * the edge glow (developer.chrome.com/blog/overscroll-behavior: `contain`
 * stops scroll chaining and disables PTR; `none` would also suppress the
 * glow -- a stronger kill than the mandate asked for, so it is not used).
 *
 * v1.0.230 -- THE PERFORMANCE REWRITE. The v1.0.229 script had a bug the
 * owner paid for in every page load: its MutationObserver watched the whole
 * DOCUMENT (`subtree: true`) and its callback APPENDED a fresh <style> on
 * every batch -- and an append is itself a mutation, so the observer fed
 * itself: every dynamic page (SPA re-renders, ad frames, animations,
 * virtually every real site) entered a style-append feedback loop that
 * stacked hundreds of <style> elements and kept the main thread busy on
 * mutation bookkeeping. The CI e2e pages were static HTML, so the loop never
 * fired there and the suite stayed green while every real site was slow --
 * the owner's "berat dan lambat memuat halaman web" report, verbatim. The
 * rewrite below makes the feedback loop impossible by construction:
 *
 *   - ONE style element per document, TAGGED (`data-rb-ptr`) -- the pin is
 *     idempotent: a re-run (a SPA's second document-start pass, an observer
 *     callback) finds the tag and does NOTHING.
 *   - The observer watches ONLY head's direct children (`childList: true`,
 *     NO `subtree`), and the callback is a cheap `querySelector` probe --
 *     body mutations cost nothing, and the probe is one tagged-selector
 *     lookup, not an append.
 *   - No frame walk: `overscroll-behavior` has to sit on the scroller
 *     itself, and a same-process iframe runs THIS script as its own
 *     document-start pass (WebViewCompat registers it for `setOf("*")`),
 *     so walking frames from the top only re-pinned what the frame had
 *     already pinned for itself.
 *   - The observer DISCONNECTS as soon as the tagged style is confirmed
 *     present: a page that keeps its head keeps its pin with the observer
 *     gone entirely, and a page that drops the style gets ONE re-pin and a
 *     re-armed observer -- a re-install path that terminates, never a
 *     watcher for the document's whole life.
 *
 * HOST SCOPE. Chromium's PTR is a browser-level affordance, not a page
 * feature, so unlike the app's policy scripts this guard is NOT wrapped in
 * [SignInHostGuard]: it must hold on Google's pages too -- the anti-abuse
 * argument for excluding Google hosts (injection reads as a client
 * anomaly) does not apply to a scroll-chaining declaration every
 * well-behaved page could carry in its own CSS.
 *
 * FORM. An IIFE assigning nothing to the page's globals except the
 * run-guard flag: the script's only page-visible residue is the one style
 * element it installs, which is the same residue a page's own stylesheet
 * would leave. No `window.*` bridge, nothing that phones home -- there is
 * nothing for a page to detect or fight beyond the style rule itself.
 */
internal object PullToRefreshGuard {

    /** The document-start script. Installed once per session, for its life. */
    const val SCRIPT = """
(function () {
  if (window.__rbNoPtr) return;
  window.__rbNoPtr = true;

  var RULE = 'html, body { overscroll-behavior-y: contain !important; }';
  var TAG = 'data-rb-ptr';

  function pin(doc) {
    try {
      if (!doc || doc.nodeType !== 9) return;
      var head = doc.head || doc.documentElement;
      if (!head) return;
      if (head.querySelector('style[' + TAG + ']')) return;
      var style = doc.createElement('style');
      style.setAttribute(TAG, 'a');
      style.textContent = RULE;
      head.appendChild(style);
    } catch (e) {}
  }

  pin(document);

  try {
    var observer = new MutationObserver(function () {
      if (document.head && document.head.querySelector('style[' + TAG + ']')) {
        observer.disconnect();
        return;
      }
      pin(document);
    });
    observer.observe(document.head || document.documentElement, { childList: true });
  } catch (e) {}
})();
"""

    /**
     * The property the script pins, as an assertion target for tests. Kept in
     * sync with [SCRIPT] by [PullToRefreshGuardTest], which fails the build if
     * the script text drifts from this value.
     */
    const val PINNED_VALUE = "overscroll-behavior-y: contain"

    /** The idempotency tag the script's one style element carries. */
    const val STYLE_TAG = "data-rb-ptr"
}
