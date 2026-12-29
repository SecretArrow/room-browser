package com.roombrowser.engine.webview

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The pre-WebView-105 late-injection wrapper, pinned as text.
 *
 * The wrapper's two halves each have a failure mode this file exists to
 * keep dead: the main-frame half must run the wrapped script through an
 * INDIRECT eval (a direct one would bind the IIFE to the wrapper's scope —
 * harmless today, a trap tomorrow), and the frame walk must survive every
 * way a frame can refuse it (cross-origin throw, CSP-blocked eval, no
 * contentWindow) without ever taking the main-frame half down with it.
 * Both ends are strings with no compiler between them, so the agreement is
 * pinned here the same way its siblings ([DownloadLedgerScriptTest],
 * [DateTimePickerScriptTest]) pin theirs.
 */
class LatePageScriptsTest {

    private val mark = "__rbDl"

    private val wrapped =
        LatePageScripts.wrap("/*SCRIPT-BODY*/(function () { return 1; })();", mark)

    @Test
    fun the_script_travels_as_an_escaped_literal() {
        // eval takes a string; the literal is the whole transport. The body
        // must appear escaped INSIDE quotes, not spliced in raw.
        assertThat(wrapped).contains("\"/*SCRIPT-BODY*/")
    }

    @Test
    fun the_main_frame_half_runs_through_an_indirect_eval() {
        // (0, eval) is the indirect form: global scope, exactly where a
        // document-start injection would have landed the script.
        assertThat(wrapped).contains("try { (0, eval)(src); } catch (e) {}")
    }

    @Test
    fun the_frame_walk_is_fully_guarded() {
        // Every step can throw on its own (cross-origin contentWindow,
        // CSP refusing a frame's eval, a page with no iframes); the walk is
        // best-effort by contract and must never take the injection down.
        assertThat(wrapped).contains("try {")
        assertThat(wrapped).contains("if (w) { try { w.eval(src); } catch (e2) {} }")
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
    fun quotes_and_newlines_in_a_script_body_survive_the_literal() {
        // A script body containing a quote, a backslash and a newline must
        // arrive intact after eval — one broken escape breaks BOTH halves.
        // Raw strings on BOTH sides so the expected form is the characters
        // themselves rather than a second escaping to disagree with.
        val hostile = """var a = "he said \"hi\"";""" + "\n" + """var b = 'line2';"""
        val wrappedHostile = LatePageScripts.wrap(hostile, mark)
        val expectedLiteral = """"var a = \"he said \\\"hi\\\"\";\nvar b = 'line2';""""
        assertThat(wrappedHostile).contains(expectedLiteral)
    }

    @Test
    fun the_progress_floor_is_the_first_plausible_document_signal() {
        // The session injects at this progress and above: the first ticks
        // are the earliest a new document's JS context exists on a provider
        // without document-start scripts.
        assertThat(LatePageScripts.MIN_PROGRESS).isEqualTo(10)
    }
}
