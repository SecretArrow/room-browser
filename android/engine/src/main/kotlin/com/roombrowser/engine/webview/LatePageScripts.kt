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
 * NO EVAL, ON PURPOSE. The wrapper's main-frame half SPLICES the script
 * inline inside its own try — not as a string handed to `eval`. An eval
 * answer is what the first draft shipped, and CI run 52466674120's own
 * logs killed it: a page whose CSP lacks `'unsafe-eval'` refuses the eval
 * call ("Refused to evaluate a string as JavaScript"), and strict-CSP
 * pages are precisely the ones the ledger exists to serve — the wrapper
 * reported `false` on the very page under test while `true` on the
 * CSP-less document before it. The native `evaluateJavascript` call that
 * carries the whole wrapper is browser-injected and no page policy governs
 * it, so the INLINE splice runs everywhere the fallback reaches at all.
 *
 * IFRAMES STILL COST A STRING — the one thing the platform offers for
 * injecting into a frame's world from the page world is a `<script>`
 * element, so the frame walk appends one carrying the script text and
 * removes it again. That is subject to the FRAME's own `unsafe-inline`
 * allowance — a frame that refuses it is skipped silently, which is the
 * same best-effort contract the walk always had (cross-origin
 * `contentWindow` access throws and is skipped: that boundary is the
 * platform's). `unsafe-inline` is a far more common allowance than the
 * `unsafe-eval` the old walk leaned on, so the walk covers more pages than
 * it did, and the main frame — where the field reports live — is covered
 * unconditionally.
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
     * same-origin iframes.
     *
     * The MAIN-FRAME half splices [script] INLINE — no eval, so no CSP can
     * refuse it. The FRAME half re-injects the same text through a
     * `<script>` element ([jsStringLiteral] carries it as an element's
     * textContent), which a frame's CSP may or may not allow — best effort
     * by contract, guarded at every step.
     *
     * [installedMark] is the global the script's own installed-guard sets
     * (`__rbDl` for the ledger, `__rbDatePick` for the date picker): the
     * wrapper ENDS by returning `String(!!window[mark])`, so an
     * `evaluateJavascript` result of "true" means the script is in force in
     * this frame and "false" means it is not — the one bit a log line can
     * carry when a provider misbehaves and the page itself says nothing.
     */
    fun wrap(script: String, installedMark: String): String {
        val frameLiteral = jsStringLiteral(script)
        val mark = jsStringLiteral(installedMark)
        return """
            (function () {
              try {
                $script
              } catch (e0) {}
              try {
                var frames = document.querySelectorAll('iframe');
                for (var i = 0; i < frames.length; i++) {
                  try {
                    var w = frames[i].contentWindow;
                    var d = w && w.document;
                    if (d && d.createElement && d.documentElement) {
                      try {
                        var s = d.createElement('script');
                        s.textContent = $frameLiteral;
                        (d.head || d.documentElement).appendChild(s);
                        s.parentNode && s.parentNode.removeChild(s);
                      } catch (e2) {}
                    }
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
     * script block as MARKUP — it becomes an element's textContent — so the
     * `<`/`&` armour the other escaper carries for inline embedding is not
     * needed here; a `</script>` sequence inside a textContent is inert,
     * the HTML parser is not reading it).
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
