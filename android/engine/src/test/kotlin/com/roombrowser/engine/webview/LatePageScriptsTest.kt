package com.roombrowser.engine.webview

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The pre-WebView-105 late-injection wrapper, pinned as text.
 *
 * The wrapper's two halves each have a failure mode this file exists to
 * keep dead. The main-frame half must SPLICE the script inline — an `eval`
 * answer was what the first draft shipped, and CI 52466674120's own logs
 * killed it: a page whose CSP lacks 'unsafe-eval' refused the eval and the
 * wrapper reported "false" on exactly the strict-CSP pages the ledger
 * exists to serve. The frame half must survive every way a frame can
 * refuse it (cross-origin throw, a frame CSP without 'unsafe-inline', no
 * contentWindow) without ever taking the main-frame half down with it.
 * Both ends are strings with no compiler between them, so the agreement
 * is pinned here the same way its siblings ([DownloadLedgerScriptTest],
 * [DateTimePickerScriptTest]) pin theirs.
 */
class LatePageScriptsTest {

    private val mark = "__rbDl"

    private val body = "/*SCRIPT-BODY*/(function () { return 1; })();"

    private val wrapped = LatePageScripts.wrap(body, mark)

    @Test
    fun the_main_frame_half_splices_the_script_inline() {
        // The body runs as its own statements inside the wrapper's try —
        // NOT as a string handed to eval, which a strict CSP refuses (CI
        // 52466674120: "Refused to evaluate a string as JavaScript" on the
        // very page under test).
        assertThat(wrapped).contains("try {\n    $body\n  } catch (e0) {}")
        assertThat(wrapped).doesNotContain("eval(")
    }

    @Test
    fun the_frame_walk_injects_through_a_script_element() {
        // The one injection primitive the page world offers for a FRAME is
        // a <script> element; the text arrives as its textContent, escaped
        // as a literal, and the element is removed again. A frame whose
        // CSP refuses inline scripts is skipped — guarded, never fatal.
        assertThat(wrapped).contains("var s = d.createElement('script');")
        assertThat(wrapped).contains("s.textContent = \"$body\"")
        assertThat(wrapped).contains("(d.head || d.documentElement).appendChild(s);")
        assertThat(wrapped).contains("s.parentNode && s.parentNode.removeChild(s);")
    }

    @Test
    fun the_frame_walk_is_fully_guarded() {
        // Every step can throw on its own (cross-origin contentWindow, a
        // frame that is not a document yet, a page with no iframes); the
        // walk is best-effort by contract and must never take the
        // main-frame half down with it.
        assertThat(wrapped).contains("try {")
        assertThat(wrapped).contains("if (d && d.createElement && d.documentElement) {")
        assertThat(wrapped).contains("} catch (e2) {}")
        assertThat(wrapped).contains("} catch (e3) {}")
        assertThat(wrapped).contains("} catch (e4) {}")
    }

    @Test
    fun the_wrapper_answers_with_the_installed_mark() {
        // The IIFE ends by returning String(!!window[mark]) — the one bit a
        // log line can carry: "true" means the script is in force in this
        // frame, "false" means it is not, and the guard itself (not the
        // wrapper) is what flips it. The mark travels ESCAPED like any
        // other literal.
        assertThat(wrapped).contains(
            "try { return String(!!window[\"__rbDl\"]); } catch (e5) { return 'mark-threw'; }"
        )
    }

    @Test
    fun the_wrapper_is_an_iife_that_leaves_no_globals_behind() {
        // The only binding it creates is local to the wrapper; the page
        // world sees the wrapped script's own globals and nothing else.
        assertThat(wrapped).startsWith("(function () {")
        assertThat(wrapped).endsWith("})();")
        assertThat(wrapped).doesNotContain("window.LatePageScripts")
    }

    @Test
    fun quotes_and_newlines_in_a_script_body_survive_the_frame_literal() {
        // The FRAME half carries the script as a string literal: a body
        // with a quote, a backslash and a newline must arrive intact after
        // one broken escape breaks the whole walk. Raw strings on BOTH
        // sides so the expected form is the characters themselves rather
        // than a second escaping to disagree with.
        val hostile = """var a = "he said \"hi\"";""" + "\n" + """var b = 'line2';"""
        val wrappedHostile = LatePageScripts.wrap(hostile, mark)
        val expectedLiteral = """"var a = \"he said \\\"hi\\\"\";\nvar b = 'line2';""""
        assertThat(wrappedHostile).contains("s.textContent = $expectedLiteral")
    }

    @Test
    fun the_progress_floor_is_the_first_plausible_document_signal() {
        // The session injects at this progress and above: the first ticks
        // are the earliest a new document's JS context exists on a provider
        // without document-start scripts.
        assertThat(LatePageScripts.MIN_PROGRESS).isEqualTo(10)
    }
}
