package com.roombrowser.engine.webview

/**
 * The page-side half of a `blob:` / `data:` download read, as text.
 *
 * Kept apart from [WebViewBlobDownloads] because it is the one part of that
 * class with no Android dependency and the one part with no compiler between
 * its two ends: the Kotlin that builds this string and the JavaScript that
 * runs it only agree by inspection, so the agreement is pinned in a unit test
 * rather than left to whoever edits the string next.
 *
 * HOW THE BYTES ARE FOUND, in order (v1.0.231 — the field-reported failures
 * were all in the finding, not the carrying):
 *
 *   1. THE LEDGER'S BLOB, directly. [DownloadLedger] wraps
 *      `URL.createObjectURL` at document start, so the page that made this
 *      blob still holds it. Reading it is an in-memory slice — no network
 *      request, so no CSP can refuse it (a strict `connect-src` without
 *      `blob:` killed the old fetch-first read on exactly the sites the user
 *      reported). Same-origin iframes' ledgers are checked too, because the
 *      blob may have been created inside one.
 *   2. `fetch` — the original route. Still right for a blob whose creation
 *      this script never saw (the ledger is off on a Google host, or the
 *      page redefined `URL.createObjectURL` after the document-start wrap).
 *   3. A `data:` URL's bytes are IN THE STRING. If fetch is refused, the URL
 *      is decoded where it stands — base64 or percent — which is pure string
 *      work no CSP governs.
 *
 * The name is the ledger's first (the anchor was clicked; the ledger recorded
 * its `download` attribute at click time even though dynamic exporters
 * remove the anchor a moment later), the DOM scan second, empty last.
 *
 * WHAT THE SCRIPT PROMISES. It ANNOUNCES the read before transferring
 * anything: `window.<interface>.begin(id, size, name)` must return true
 * first, which is how a file over the native cap is refused before a single
 * byte moves. It then calls `window.<interface>.chunk(id, seq, base64, last,
 * error, name)` once per window, in ascending `seq` from 0, ending with
 * `last = true` — either on the empty final call or on the error call. Each
 * window is `blob.slice(start, end).arrayBuffer()`, bounded to [SLICE_BYTES]
 * in page memory at a time, joined in 0x8000-character runs before `btoa`
 * because `String.fromCharCode.apply` has an argument-count ceiling. It stops
 * slicing as soon as the native side returns false, which is how a refused
 * or abandoned read avoids base64-ing a file nobody will take.
 */
internal object BlobReaderScript {

    /** Slice size, small enough that one base64 string stays cheap. */
    private const val SLICE_BYTES = 256 * 1024

    fun forUrl(id: String, url: String): String = """
        (function () {
          var ID = ${stringLiteral(id)};
          var URL_ = ${stringLiteral(url)};
          var SLICE = $SLICE_BYTES;
          function ledgers() {
            var found = [];
            try { if (window.${DownloadLedger.GLOBAL}) found.push(window.${DownloadLedger.GLOBAL}); } catch (e) {}
            try {
              var frames = document.querySelectorAll('iframe');
              for (var i = 0; i < frames.length; i++) {
                try {
                  var w = frames[i].contentWindow;
                  if (w && w.${DownloadLedger.GLOBAL}) found.push(w.${DownloadLedger.GLOBAL});
                } catch (e) {}
              }
            } catch (e) {}
            return found;
          }
          function hint() {
            var ledgers_ = ledgers();
            for (var i = 0; i < ledgers_.length; i++) {
              try {
                var names = ledgers_[i].names;
                if (names && names[URL_]) return names[URL_];
              } catch (e) {}
            }
            try {
              var links = document.querySelectorAll('a[download]');
              for (var j = 0; j < links.length; j++) {
                if (links[j].href === URL_) return links[j].getAttribute('download') || '';
              }
            } catch (e) {}
            return '';
          }
          function directBlob() {
            var ledgers_ = ledgers();
            for (var i = 0; i < ledgers_.length; i++) {
              try {
                var blobs = ledgers_[i].blobs;
                if (blobs && blobs[URL_]) return blobs[URL_];
              } catch (e) {}
            }
            return null;
          }
          function decodeDataUrl() {
            var comma = URL_.indexOf(',');
            var meta = URL_.substring(5, comma);
            var payload = URL_.substring(comma + 1);
            var bytes;
            if (/;base64$/i.test(meta)) {
              var bin = atob(payload);
              bytes = new Uint8Array(bin.length);
              for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
            } else {
              var text = decodeURIComponent(payload);
              bytes = new Uint8Array(text.length);
              for (var j = 0; j < text.length; j++) bytes[j] = text.charCodeAt(j) & 0xff;
            }
            return new Blob([bytes]);
          }
          var name = hint();
          function transfer(blob) {
            if (!window.${WebViewBlobDownloads.INTERFACE} ||
                typeof window.${WebViewBlobDownloads.INTERFACE}.begin !== 'function') {
              // Report through the error channel only when the channel
              // itself is half-there: the original form dereferenced the
              // very interface it had just declared absent, so the report
              // itself threw, the rejection went unhandled, and the read
              // died on the 120 s watchdog instead of immediately.
              if (window.${WebViewBlobDownloads.INTERFACE} &&
                  typeof window.${WebViewBlobDownloads.INTERFACE}.chunk === 'function') {
                window.${WebViewBlobDownloads.INTERFACE}.chunk(
                  ID, 0, '', true, 'the page could not start the transfer', name
                );
              }
              return;
            }
            if (!window.${WebViewBlobDownloads.INTERFACE}.begin(ID, blob.size, name)) return;
            var seq = 0;
            function send() {
              var start = seq * SLICE;
              if (start >= blob.size) {
                window.${WebViewBlobDownloads.INTERFACE}.chunk(ID, seq, '', true, '', name);
                return;
              }
              var slice = blob.slice(start, Math.min(start + SLICE, blob.size));
              slice.arrayBuffer().then(function (buf) {
                var bytes = new Uint8Array(buf);
                var bin = '';
                for (var k = 0; k < bytes.length; k += 0x8000) {
                  bin += String.fromCharCode.apply(null, bytes.subarray(k, k + 0x8000));
                }
                var keep = window.${WebViewBlobDownloads.INTERFACE}.chunk(
                  ID, seq, btoa(bin), false, '', name
                );
                seq++;
                if (keep) setTimeout(send, 0);
              }).catch(function (e) {
                window.${WebViewBlobDownloads.INTERFACE}.chunk(
                  ID, 0, '', true, String((e && e.message) || e), name
                );
              });
            }
            send();
          }
          var direct = directBlob();
          if (direct) {
            transfer(direct);
            return;
          }
          fetch(URL_).then(function (r) { return r.blob(); }).then(transfer).catch(function (e) {
            if (/^data:/i.test(URL_)) {
              try { transfer(decodeDataUrl()); return; } catch (e2) {}
            }
            window.${WebViewBlobDownloads.INTERFACE}.chunk(
              ID, 0, '', true, String((e && e.message) || e), name
            );
          });
        })();
    """.trimIndent()

    /**
     * A Kotlin string as a JavaScript literal, quotes and newlines escaped.
     *
     * The angle-bracket and ampersand escapes are not about JavaScript at all:
     * this text is injected into a document, and `</script>` or `<!--` inside a
     * string literal is enough to end the block early in some embeddings.
     */
    fun stringLiteral(value: String): String = buildString {
        append('"')
        value.forEach { c ->
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '<' -> append("\\u003c")
                '>' -> append("\\u003e")
                '&' -> append("\\u0026")
                else -> append(c)
            }
        }
        append('"')
    }
}
