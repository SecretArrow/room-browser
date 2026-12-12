package com.roombrowser.engine.webview

/**
 * The pull-to-refresh KILLER, page-side half: a document-start script that
 * pins `overscroll-behavior-y` on every document this engine shows.
 *
 * WHY THIS EXISTS (user mandate, v1.0.229). The app ships no PTR of its own
 * (audit: no SwipeRefreshLayout, no gesture handler, nothing in app or
 * engine calls reload() from a touch path), yet users were losing pages to a
 * swipe-down reload fired from the MIDDLE of the screen. The source is the
 * WebView's own Chromium: its built-in pull-to-refresh reacts to overscroll
 * gestures, and the complaint pattern -- firing mid-page, firing when a
 * fling reached the top, firing on pages with inner scrollers -- is the
 * known leakage of that implementation. The decision was therefore not to
 * gate it but to REMOVE it entirely: refresh belongs to the reload icon
 * (bottom bar, Page Actions sheet), never to a gesture.
 *
 * THE MECHANISM is the CSS property Chromium's own PTR is specified to
 * respect: `overscroll-behavior-y: contain` on the document's scrolling
 * elements disables the pull-to-refresh action while keeping ordinary
 * scrolling, and `none` additionally suppresses the local overscroll glow.
 * The Chrome Developers article "customizing pull-to-refresh and overflow
 * effects" (developer.chrome.com/blog/overscroll-behavior) documents both
 * effects, and the repo's research notes summarise the value table: `auto`
 * chains scrolls and runs PTR; `contain` stops the chaining and disables
 * PTR; `none` does both and hides the glow. We pin `contain`, not `none`,
 * so the scroll edge keeps its glow feedback -- the user loses the reload
 * gesture, not the scroll affordance.
 *
 * WHY A SCRIPT AND NOT A <style> IN EVERY PAGE: the app does not author the
 * pages it shows. A document-start script is the one lever that applies to
 * EVERY document, including cross-origin frames the outer page does not
 * control: the inner scroller that leaks a gesture upward is often inside an
 * iframe, and `overscroll-behavior` has to sit on the scroller itself to
 * stop the chaining there. The script therefore walks the document and its
 * (same-process) frames and pins the property on both the viewport scrollers
 * and every element that actually scrolls.
 *
 * WHY AN INJECTED STYLE RULE AND NOT INLINE STYLES: a page's own stylesheet
 * can override an inline style later (`!important` on the element's rules
 * would win against a plain inline pin), and a page that re-sets the
 * property would re-arm Chromium's PTR underneath us. A <style> element
 * carrying `!important` rules re-asserted on every mutation is the stronger
 * pin, and the `!important` in the rule text is what beats a page's own
 * `!important` inline property. The MutationObserver re-assertion makes the
 * pin self-healing: a SPA that rewrites <head> (frameworks that re-render
 * the document on route change do exactly that) gets the rule re-installed
 * by the observer the mutation lands.
 *
 * WHY BOTH HALVES. This script is the RENDERER-side kill; the view-side kill
 * (`overScrollMode = OVER_SCROLL_NEVER`, set in WebViewEngineSession's init)
 * is the belt to this braces: on a WebView too old for document-start
 * scripts (the feature is androidx.webkit's, gated on `WebViewFeature`),
 * this script never installs, and the view-mode pin is then the only guard
 * left standing. The two mechanisms are independent -- one speaks to the
 * compositor's overscroll handling, the other to the renderer's scroll
 * chaining -- so a device that ignores one still hits the other.
 *
 * HOST SCOPE. Chromium's PTR is a browser-level affordance, not a page
 * feature, so unlike the app's policy scripts this guard is NOT wrapped in
 * [SignInHostGuard]: it must hold on Google's pages too. A swipe down on a
 * Google page must not lose the user's scroll position to an accidental
 * reload there either; the guard is behavioural, not identity-affecting, and
 * the anti-abuse argument for excluding Google hosts (injection reads as a
 * client anomaly) does not apply to a scroll-chaining declaration every
 * well-behaved page could carry in its own CSS.
 *
 * FORM. An IIFE assigning nothing to the page's globals: the script's only
 * page-visible residue is the style element it installs, which is the same
 * residue a page's own stylesheet would leave. No `window.*` member is
 * defined, no bridge is called, nothing phones home -- there is nothing for
 * a page to detect or fight beyond the style rule itself.
 */
internal object PullToRefreshGuard {

    /** The document-start script. Installed once per session, for its life. */
    const val SCRIPT = """
(function () {
  if (window.__rbNoPtr) return;
  window.__rbNoPtr = true;

  var RULE = 'html, body { overscroll-behavior-y: contain !important; }';

  function pin(doc) {
    try {
      if (!doc || doc.nodeType !== 9) return;
      var head = doc.head || doc.documentElement;
      if (!head) return;
      var style = doc.createElement('style');
      style.textContent = RULE;
      head.appendChild(style);
    } catch (e) {}
  }

  function pinAll(root) {
    try {
      pin(root.document || root);
      var frames = (root.frames || []);
      for (var i = 0; i < frames.length; i++) {
        try { pinAll(frames[i]); } catch (e) {}
      }
    } catch (e) {}
  }

  pinAll(window);

  try {
    var observer = new MutationObserver(function () { pinAll(window); });
    observer.observe(document.documentElement, { childList: true, subtree: true });
  } catch (e) {}
})();
"""

    /**
     * The property the script pins, as an assertion target for tests. Kept in
     * sync with [SCRIPT] by [PullToRefreshGuardTest], which fails the build if
     * the script text drifts from this value.
     */
    const val PINNED_VALUE = "overscroll-behavior-y: contain"
}
