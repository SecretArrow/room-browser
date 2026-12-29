package com.roombrowser.engine.webview

/**
 * The pre-WebView-105 fallback for the engine's page-world scripts.
 *
 * WHY THIS EXISTS. The download ledger and the date/time picker activation
 * script reach the page through
 * `WebViewCompat.addDocumentStartJavaScript` — a provider feature that
 * exists only from WebView 105 (androidx.webkit calls it
 * DOCUMENT_START_SCRIPT; on an older provider the compatibility check
 * answers false and the installers deliberately no-op). The v1.0.231 fixes
 * for the four field-reported download/date bugs leaned on that API alone,
 * which silently left every older provider with none of them: date fields
 * still did nothing, blob names still fell back to `download-<millis>`, and
 * strict-CSP blob reads still died. The CI emulator is the most prominent
 * such provider (API 30 default image, WebView 83), which is what turned
 * the blob e2e red the moment it started asserting the ledger's behaviour —
 * and a red pipeline is what kept the fixes from ever shipping.
 *
 * WHAT THE FALLBACK DOES. When the provider cannot run document-start
 * scripts, the session injects the SAME script texts through
 * `evaluateJavascript` at the earliest points a new document can be
 * reached: the first progress callback, [android.webkit.WebViewClient.onPageCommitVisible]
 * and [android.webkit.WebViewClient.onPageFinished]. That is later than a
 * true document start, and the gap is real: a page that builds its blob AT
 * PARSE TIME can beat the wrap and remain unreachable on an old provider
 * (the reader's fetch fallback is then CSP's to refuse). But the shapes the
 * field reports were built from — a user clicking an export button that
 * creates the blob, and a user tapping a date field — happen long after
 * any of these callbacks, so the wrap and the click listeners are in place
 * in time everywhere the fallback runs at all.
 *
 * THE WRAP ITSELF. [wrap] turns a script text into an IIFE that (1) runs
 * the script in THIS frame through an indirect `eval` — indirect so the
 * IIFE lands in the global scope exactly as a document-start injection
 * would — and (2) walks `iframe`s, running the same text inside each
 * same-origin frame's own `window.eval`. The document-start API injects
 * into every frame on its own; `evaluateJavascript` reaches only the main
 * frame, so the walk is what keeps a date field inside a same-origin
 * iframe answerable on an old provider. A cross-origin frame throws on
 * `contentWindow` property access and is skipped — that boundary is the
 * platform's. A page whose CSP forbids `eval` refuses the frame walk the
 * same way; the main-frame half is unaffected because it is the NATIVE
 * `evaluateJavascript` call, which no page policy governs.
 *
 * IDEMPOTENCE IS THE SCRIPT'S, NOT THE WRAP'S. Both wrapped scripts begin
 * with their own installed-guard (`if (window.__rbDl) return` /
 * `if (window.__rbDatePick) return`), so the repeated injections at
 * progress, commit and finish are no-ops after the first one that lands —
 * and so is a frame walk that reaches a frame the document-start path had
 * already covered on a newer provider.
 */
internal object LatePageScripts {

    /** The progress at and after which the session injects — see [WebViewEngineSession]. */
    const val MIN_PROGRESS = 10

    /**
     * [script] as a self-contained main-frame injection that also reaches
     * same-origin iframes. The script text becomes a JSON-style JS string
     * literal — [jsStringLiteral] — because `eval` takes a string, and the
     * whole frame walk is best-effort by design (every step guarded).
     *
     * [installedMark] is the global the script's own installed-guard sets
     * (`__rbDl` for the ledger, `__rbDatePick` for the date picker): the
     * wrapper ENDS by returning `String(!!window[mark])`, so an
     * `evaluateJavascript` result of "true" means the script is in force in
     * this frame and "false" means it is not — the one bit a log line can
     * carry when a provider misbehaves and the page itself says nothing.
     */
    fun wrap(script: String, installedMark: String): String {
        val literal = jsStringLiteral(script)
        val mark = jsStringLiteral(installedMark)
        return """
            (function () {
              var src = $literal;
              try { (0, eval)(src); } catch (e) {}
              try {
                var frames = document.querySelectorAll('iframe');
                for (var i = 0; i < frames.length; i++) {
                  try {
                    var w = frames[i].contentWindow;
                    if (w) { try { w.eval(src); } catch (e2) {} }
                  } catch (e3) {}
                }
              } catch (e4) {}
              try { return String(!!window[$mark]); } catch (e5) { return 'mark-threw'; }
            })();
        """.trimIndent()
    }

    /**
     * A Kotlin string as a JavaScript literal. The escaping twin of
     * [BlobReaderScript.stringLiteral] — kept a deliberate copy rather than
     * a shared helper so this object stands alone for the unit test that
     * pins it; the cases are the same: quote, backslash and the two line
     * ends, everything else passes through (this text never enters an HTML
     * script block, so the `<`/`&` armour the other escaper carries for
     * inline embedding is not needed here — the native evaluateJavascript
     * API takes the text raw).
     */
    private fun jsStringLiteral(value: String): String = buildString {
        append('"')
        value.forEach { c ->
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(c)
            }
        }
        append('"')
    }
}
