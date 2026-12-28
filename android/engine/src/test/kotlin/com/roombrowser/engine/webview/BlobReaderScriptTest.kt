package com.roombrowser.engine.webview

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The page-side reader, pinned as text.
 *
 * This is the one part of the blob download with no compiler between its two
 * ends: [BlobReaderScript] builds a JavaScript string that calls back into a
 * Kotlin object by name and by arity, and nothing but this test would notice if
 * the two drifted apart. A mismatch does not fail loudly — the read simply
 * never reports, and the user sees a download that did nothing.
 *
 * The contract pinned here is begin-then-chunks: one
 * `begin(id, size, name)` before anything moves, then the chunk pump — and the
 * payload itself is read as a Blob through windowed `slice` calls, never as
 * one whole ArrayBuffer in the page's heap.
 */
class BlobReaderScriptTest {

    private val url = "blob:https://example.com/5b1f6f0c-0e0e-4c1a-9a3e-2f6f9d0f8a11"

    @Test
    fun the_script_calls_the_interface_the_bridge_registers() {
        assertThat(BlobReaderScript.forUrl("id", url))
            .contains("window.${WebViewBlobDownloads.INTERFACE}.chunk")
    }

    @Test
    fun the_id_and_the_url_arrive_as_escaped_literals() {
        val script = BlobReaderScript.forUrl("id-1", url)
        assertThat(script).contains("var ID = \"id-1\";")
        assertThat(script).contains("var URL_ = \"$url\";")
    }

    @Test
    fun a_url_cannot_break_out_of_its_literal() {
        // The URL comes from a page's own anchor, so it is hostile input by
        // default: a quote would end the literal and the rest would run.
        val script = BlobReaderScript.forUrl("id", "blob:https://example.com/\"></script><script>")
        assertThat(script).doesNotContain("</script>")
        assertThat(script).doesNotContain("\">")
        assertThat(script).contains("\\u003c")
    }

    @Test
    fun the_literal_escaper_quotes_everything_javascript_would_end_on() {
        assertThat(BlobReaderScript.stringLiteral("a\"b\\c\nd"))
            .isEqualTo("\"a\\\"b\\\\c\\nd\"")
    }

    @Test
    fun an_empty_file_still_finishes_the_read() {
        // Without this call a zero-byte export would leave the native side
        // waiting for a final slice that never comes.
        assertThat(BlobReaderScript.forUrl("id", url))
            .contains("chunk(ID, seq, '', true, '', name)")
    }

    @Test
    fun a_failed_read_reports_itself_instead_of_hanging() {
        assertThat(BlobReaderScript.forUrl("id", url))
            .contains("ID, 0, '', true, String((e && e.message) || e)")
    }

    @Test
    fun the_reader_stops_when_the_native_side_says_so() {
        assertThat(BlobReaderScript.forUrl("id", url))
            .contains("if (keep) setTimeout(send, 0);")
    }

    @Test
    fun the_page_name_comes_from_the_download_attribute() {
        // The URL of a blob names a UUID, so the anchor is the only place the
        // page ever states a filename.
        assertThat(BlobReaderScript.forUrl("id", url))
            .contains("querySelectorAll('a[download]')")
    }

    @Test
    fun the_response_is_read_as_a_blob_not_one_whole_array_buffer() {
        // G-8: the old script answered the fetch with r.arrayBuffer(), which
        // materialised the entire payload in the page's heap before the first
        // byte moved and could OOM the renderer on a real export. The response
        // is read as a Blob, and only each window pays for its own ArrayBuffer.
        val script = BlobReaderScript.forUrl("id", url)
        assertThat(script).contains("return r.blob()")
        assertThat(script).doesNotContain("r.arrayBuffer()")
        assertThat(script).contains("slice.arrayBuffer()")
    }

    @Test
    fun the_read_is_windowed_through_blob_slices() {
        // One window at a time in page memory: the slice is bounded by SLICE
        // (256 KiB) at the front and the blob's own size at the back.
        val script = BlobReaderScript.forUrl("id", url)
        assertThat(script)
            .contains("var slice = blob.slice(start, Math.min(start + SLICE, blob.size))")
        assertThat(script).contains("var SLICE = ${256 * 1024};")
    }

    @Test
    fun the_read_is_announced_before_anything_is_transferred() {
        // The begin handshake is what lets the native side refuse an over-cap
        // file before a single byte crosses the bridge, so the begin call has
        // to precede the data pump in the generated script — measured against
        // the btoa call, which is the first thing that encodes payload bytes.
        val script = BlobReaderScript.forUrl("id", url)
        val beginAt = script.indexOf(".begin(ID, blob.size, name)")
        val dataAt = script.indexOf("btoa(bin)")
        assertThat(beginAt).isAtLeast(0)
        assertThat(dataAt).isAtLeast(0)
        assertThat(beginAt).isLessThan(dataAt)
    }

    @Test
    fun a_refused_begin_stops_the_read_without_transferring() {
        // A false from begin is a refusal: the script must return without
        // slicing, not fall through into the pump.
        assertThat(BlobReaderScript.forUrl("id", url))
            .contains("if (!window.${WebViewBlobDownloads.INTERFACE}.begin(ID, blob.size, name)) return;")
    }

    @Test
    fun a_missing_begin_half_is_reported_like_any_other_failure() {
        // Defensive, for a page world whose interface lacks begin: the read
        // fails through the normal error channel instead of hanging the native
        // side until its watchdog fires.
        assertThat(BlobReaderScript.forUrl("id", url))
            .contains("typeof window.${WebViewBlobDownloads.INTERFACE}.begin !== 'function'")
    }

    @Test
    fun the_ledgers_blob_is_read_before_any_fetch_is_attempted() {
        // v1.0.231: a blob the page still holds is an in-memory object -- no
        // request, so no CSP can refuse it (a strict `connect-src` without
        // `blob:` killed the fetch-first read on exactly the sites the user
        // reported). The ledger lookup has to come FIRST, and the whole
        // read must be able to finish without fetch ever running.
        val script = BlobReaderScript.forUrl("id", url)
        val ledgerAt = script.indexOf(DownloadLedger.BLOB_LOOKUP)
        val fetchAt = script.indexOf("fetch(URL_)")
        assertThat(ledgerAt).isAtLeast(0)
        assertThat(fetchAt).isAtLeast(0)
        assertThat(ledgerAt).isLessThan(fetchAt)
    }

    @Test
    fun the_direct_read_short_circuits_the_fetch_entirely() {
        // When the ledger holds the blob there is nothing to fall through
        // to: the transfer runs on the direct object and returns before the
        // fetch line is ever reached.
        val script = BlobReaderScript.forUrl("id", url)
        assertThat(script).contains("var direct = directBlob();")
        assertThat(script).contains("if (direct) {")
        assertThat(script).contains("transfer(direct);")
        val directAt = script.indexOf("if (direct) {")
        val fetchAt = script.indexOf("fetch(URL_)")
        assertThat(directAt).isLessThan(fetchAt)
    }

    @Test
    fun a_data_url_decodes_itself_when_fetch_is_refused() {
        // A data: URL's bytes are in the string; when the fetch is refused
        // (CSP again) the bytes are decoded where they stand -- atob for the
        // base64 form, percent-decoding otherwise -- and the same transfer
        // runs. No fetch can be REQUIRED for a data: URL.
        val script = BlobReaderScript.forUrl("id", "data:application/pdf;base64,JVBERi0=")
        assertThat(script).contains("/^data:/i.test(URL_)")
        assertThat(script).contains("atob(payload)")
        assertThat(script).contains("decodeURIComponent(payload)")
        // The local decode is a FALLBACK: the fetch attempt still comes
        // first, so a page that can serve it either way keeps the old path.
        // (The decode's own function definition sits anywhere; the CALL is
        // the fallback, and that is what is ordered against fetch.)
        val decodeAt = script.indexOf("transfer(decodeDataUrl())")
        val fetchAt = script.indexOf("fetch(URL_)")
        assertThat(decodeAt).isGreaterThan(fetchAt)
    }

    @Test
    fun the_name_comes_from_the_ledger_before_the_dom_scan() {
        // Dynamic exporters remove the anchor right after a.click(), so the
        // DOM scan at read time finds nothing; the ledger captured the name
        // at click time. Ledger first, DOM second.
        val script = BlobReaderScript.forUrl("id", url)
        val ledgerNameAt = script.indexOf("names[URL_]")
        val domScanAt = script.indexOf("querySelectorAll('a[download]')")
        assertThat(ledgerNameAt).isAtLeast(0)
        assertThat(domScanAt).isAtLeast(0)
        assertThat(ledgerNameAt).isLessThan(domScanAt)
    }

    @Test
    fun same_origin_iframe_ledgers_are_searched_for_both_name_and_blob() {
        // A blob created inside a same-origin iframe is reachable from the
        // main frame (the read runs there), but its ledger lives on the
        // iframe's window; both lookups must walk the frames.
        val script = BlobReaderScript.forUrl("id", url)
        assertThat(script).contains("frames[i].contentWindow")
    }
}
