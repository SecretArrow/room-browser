package com.roombrowser.engine.webview

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The download ledger, pinned as text.
 *
 * The ledger is a document-start script with no compiler between the
 * Kotlin that builds it and the JavaScript that runs it. Its two jobs are
 * the two things the read-time path used to lose: the NAME a page gave a
 * download (an anchor removed right after `a.click()` was invisible to the
 * later DOM scan, so the file landed as `download-<millis>`) and the BYTES
 * themselves (reading a blob back needed `fetch`, which a strict
 * `connect-src` refuses). Both are captured AT THE MOMENT the page makes
 * them known, which is why the shapes below are pinned.
 */
class DownloadLedgerScriptTest {

    private val script = DownloadLedger.SCRIPT

    @Test
    fun the_ledger_wraps_createObjectURL_and_keeps_the_blob() {
        // The blob itself, held at creation: a later read becomes an
        // in-memory slice no CSP can veto. The wrapper calls straight
        // through -- the page's own URL comes back unchanged.
        assertThat(script).contains("URL.createObjectURL = function (obj) {")
        assertThat(script).contains("blobs[url] = obj;")
        assertThat(script).contains("origCreate.call(URL, obj)")
    }

    @Test
    fun a_revoked_object_url_stops_holding_its_blob() {
        // Revoke is the page saying the blob is done; the ledger agrees,
        // and still calls the original revoke.
        assertThat(script).contains("delete window.__rbDl.blobs[url];")
        assertThat(script).contains("origRevoke.call(URL, url)")
    }

    @Test
    fun the_blob_ledger_is_bounded() {
        // A page that creates thousands of object URLs without revoking
        // keeps the most recent [DownloadLedger] MAX_TRACKED blobs -- an
        // unbounded map would be a leak of the page's own making, doubled.
        assertThat(script).contains("if (keys.length > 16) delete blobs[keys[0]];")
    }

    @Test
    fun the_name_is_captured_at_click_time_in_the_capture_phase() {
        // Capture phase, so the page's own click handlers -- the ones that
        // remove the anchor -- run AFTER the name is recorded. The
        // `a[download]` match is the only place a page states a filename
        // for a blob.
        assertThat(script).contains("document.addEventListener('click', function (e) {")
        assertThat(script).contains("e.target.closest('a[download]')")
        assertThat(script).contains(", true);")
    }

    @Test
    fun the_ledger_defines_itself_once_per_document() {
        // Document-start scripts run per frame and per navigation; the
        // guard means a second pass never double-wraps createObjectURL.
        assertThat(script).contains("if (window.__rbDl) return;")
    }

    @Test
    fun every_wrap_lives_inside_its_own_try_so_a_sealed_page_cannot_break_the_rest() {
        // URL.createObjectURL can be non-writable on hardened pages; the
        // wrapper's failure must not take the click listener down with it.
        val wrapStart = script.indexOf("URL.createObjectURL = function (obj) {")
        val clickStart = script.indexOf("document.addEventListener('click'")
        assertThat(wrapStart).isAtLeast(0)
        assertThat(clickStart).isGreaterThan(wrapStart)
        // The click listener is registered outside the wrap's try block.
        val wrapTryEnd = script.indexOf("} catch (e) {}", wrapStart)
        assertThat(wrapTryEnd).isLessThan(clickStart)
    }
}
