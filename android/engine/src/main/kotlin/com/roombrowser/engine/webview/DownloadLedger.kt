package com.roombrowser.engine.webview

/**
 * The download ledger, as a document-start script: everything this engine
 * needs to know about a page's downloads, recorded AT THE MOMENT the page
 * makes it known, because later is too late.
 *
 * WHY THIS EXISTS (v1.0.231). Two field reports traced back to the same gap:
 * the engine only asked the page about a download when the DOWNLOAD EVENT
 * arrived, and by then the page had already thrown the answers away.
 *
 * NAMES. A `blob:` URL's last segment is a UUID — the only place a page
 * states a filename is the anchor's `download` attribute. [BlobReaderScript]'s
 * DOM scan looked for `a[download]` at read time, but pages that export files
 * build the anchor DYNAMICALLY — `a.click(); a.remove()` — so by the time the
 * reader ran, the anchor was gone, the name came back empty, and the file
 * landed as `download-<millis>`. The ledger records the name in a
 * CAPTURE-phase click listener: the click is the last moment the anchor is
 * guaranteed to exist, dynamic or not.
 *
 * BYTES. Reading a `blob:` URL back needs `fetch()` in the page — and
 * `fetch` answers to the page's Content-Security-Policy. A strict `connect-src`
 * that does not list `blob:` refuses the read ("Refused to connect to
 * 'blob:…'"), the transfer dies, and the user's report is "blob download masih
 * gagal". But the page does not need to be asked at all: every blob URL this
 * page downloads was CREATED by this page, through `URL.createObjectURL` —
 * so the ledger wraps it and keeps the Blob itself, and the read becomes a
 * direct slice of an in-memory object no CSP can veto. The wrap is installed
 * at document start, before any page script runs, and it calls straight
 * through to the original — the URL a page gets back is byte-identical to
 * the one it always got.
 *
 * FRAMES. Document-start scripts run in EVERY frame (`setOf("*")`), so each
 * iframe keeps its OWN ledger. A same-origin frame's blob is reachable from
 * the main frame (the read walks `contentWindow.__rbDl` — same-origin window
 * properties are readable, and a cross-origin frame's simply throws and is
 * skipped). A CROSS-ORIGIN frame's blobs stay out of reach: its window is
 * sealed, and that boundary belongs to the platform, not to this app.
 *
 * MEMORY. A blob the page never revokes stays alive in the page's own
 * registry anyway — the blob URL store holds it until revoke or unload — so
 * the ledger adds no leak the page has not already made. The map is capped
 * at the last [MAX_TRACKED] creations anyway (insertion order; revoke
 * removes), and it dies with the document.
 *
 * SCOPE. Wrapped in [SignInHostGuard] like the engine's other page-world
 * scripts: a wrapped `URL.createObjectURL` is a page-visible patch, and on a
 * Google sign-in host that patch is a self-inflicted anomaly even when the
 * intent is plumbing. Downloads on those hosts fall back to the read the
 * engine always had (`fetch`), which is exactly the pre-ledger behaviour.
 */
internal object DownloadLedger {

    /** The page-visible member the reader scripts read: `window.__rbDl`. */
    const val GLOBAL = "__rbDl"

    /** How many recent object URLs keep their Blob at once. */
    private const val MAX_TRACKED = 16

    const val SCRIPT = """
(function () {
  if (window.__rbDl) return;
  window.__rbDl = { names: {}, blobs: {} };
  try {
    var origCreate = URL.createObjectURL;
    var origRevoke = URL.revokeObjectURL;
    URL.createObjectURL = function (obj) {
      var url = origCreate.call(URL, obj);
      try {
        if (url && typeof Blob !== 'undefined' && obj instanceof Blob) {
          var blobs = window.__rbDl.blobs;
          blobs[url] = obj;
          var keys = Object.keys(blobs);
          if (keys.length > $MAX_TRACKED) delete blobs[keys[0]];
        }
      } catch (e) {}
      return url;
    };
    URL.revokeObjectURL = function (url) {
      try { delete window.__rbDl.blobs[url]; } catch (e) {}
      return origRevoke.call(URL, url);
    };
  } catch (e) {}
  document.addEventListener('click', function (e) {
    try {
      var a = e.target && e.target.closest ? e.target.closest('a[download]') : null;
      if (a && a.href) window.__rbDl.names[a.href] = a.getAttribute('download') || '';
    } catch (err) {}
  }, true);
})();
"""

    /**
     * The page-side lookup the READER does: the blob for [url] when a ledger
     * holds it, else null. Shared by [BlobReaderScript]'s test as the
     * contract text both ends agree on.
     */
    const val BLOB_LOOKUP = "blobs[URL_]"
}
