package com.roombrowser

import android.content.Context
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.roombrowser.browser.engine.ProfileEngine
import com.roombrowser.domain.model.Profile
import com.roombrowser.domain.model.ProfileId
import com.roombrowser.engine.EngineDownloadStream
import com.roombrowser.engine.EngineSession
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * A download whose bytes only exist inside the page.
 *
 * WHY THIS TEST EXISTS. A page that exports a file builds a `Blob` and points an
 * anchor at `URL.createObjectURL(blob)`. WebView reports that as a download with
 * a `blob:https://origin/uuid` URL, and the app used to hand that URL to its HTTP
 * download engine — which cannot fetch it, so the row appeared and died on the
 * scheme while the file the page had already built was never written. The fix
 * reads the bytes out of the page instead; this drives the REAL engine session
 * through the app's own [ProfileEngine] facade to prove the whole path works on
 * an actual WebView: the injected reader script, the `RoomBlob` interface, the
 * slice-by-slice transport, the temp file, and the name the anchor carried.
 *
 * The payload is deliberately larger than one slice, so the chunking is
 * exercised rather than assumed.
 *
 * ONE METHOD ON PURPOSE. The class used to carry two methods, each with its
 * own setUp/tearDown — two WebViews created and destroyed a few hundred
 * milliseconds apart in the same process. On the CI emulator's WebView 83
 * that churn is the exact shape the child-process launcher mishandles: the
 * first session's renderer is killed mid-bind by the teardown while the
 * second session's renderer never connects at all, so the second method's
 * page never LOADS (no request ever reaches the server) and every
 * page-script assertion times out against a document that does not exist.
 * CI run 52444879111 pinned this: "ChildProcessConnection.start failed",
 * then silence, then a 30 s timeout on `window.__rbDl`. ONE session for the
 * whole class — both scenarios inside it — removes the churn entirely.
 *
 * The engine runs in `:browser` for the app, but instrumentation runs in the
 * default process, so the session created here is a real WebView in THIS
 * process — the same posture [DevToolsProtocolSpikeE2eTest] takes.
 */
@RunWith(AndroidJUnit4::class)
class BlobDownloadE2eTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val targetContext: Context = instrumentation.targetContext

    private lateinit var server: MockWebServer
    private var session: EngineSession? = null

    private val payloadBytes = 700_000
    private val fileName = "e2e-export.bin"

    @Before
    fun setUp() {
        E2eDeterminism.suppressOrganicNetworkWarnings()
        server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setHeader("Content-Type", "text/html; charset=utf-8")
                // The strict-CSP page a real export site runs: a read that
                // needs fetch(blob:...) dies here ("connect-src 'self'"
                // does not cover a blob URL), so the read has to come from
                // the ledger's copy of the blob itself. `script-src
                // 'unsafe-inline'` is the test page's own bootstrap, not a
                // hole in the policy under test.
                .setHeader(
                    "Content-Security-Policy",
                    "default-src 'self'; connect-src 'self'; script-src 'self' 'unsafe-inline'"
                )
                .setBody(page())
        )
        server.start()

        session = newSession()
        session?.let { load(it) }
    }

    @After
    fun tearDown() {
        session?.let { s ->
            instrumentation.runOnMainSync { runCatching { s.close() } }
        }
        session = null
        runCatching { server.shutdown() }
    }

    @Test
    fun a_blob_download_is_read_out_of_the_page_and_handed_back_whole() {
        val s = session
        if (s == null) {
            fail("the engine created no session in this process")
            return
        }

        // THE LEDGER FIRST, WHICHEVER WAY IT ARRIVED. On a modern provider
        // it is a document-start script; on the CI emulator's WebView 83 the
        // document-start API does not exist and the engine injects it late
        // (first progress / commit / finish — see LatePageScripts). Export
        // buttons run at click time, so both are in place long before this
        // assertion — and waiting for the mark here is what makes the click
        // below deterministic on BOTH providers instead of racing whichever
        // of the two injection paths this device has.
        val ledgerReady = evalString("window.__rbDl ? 'ledger' : null")
        if (ledgerReady == null) {
            fail(
                "the download ledger never installed (neither as a document-start " +
                    "script nor as the pre-105 late injection), so a blob download " +
                    "on this provider would lose its name and its bytes. " +
                    "Page state: ${diagnostics()}"
            )
            return
        }

        // ---- 1. A blob the page never created comes back as nothing -------
        // (the reader's fetch fallback is CSP-refused on this page and the
        // bogus URL is in no ledger: the only honest answer is null, and it
        // must arrive FAST rather than ride the watchdog.)
        val unreadableLatch = CountDownLatch(1)
        val unreadable = AtomicReference<EngineDownloadStream?>(null)
        s.openDownloadStream("blob:${server.url("/")}missing-object") {
            unreadable.set(it)
            unreadableLatch.countDown()
        }
        assertTrue(
            "a bogus blob URL never answered — the read hung instead of refusing",
            unreadableLatch.await(60, TimeUnit.SECONDS)
        )
        assertNull(
            "a blob the page never created must come back as nothing, not as an empty file",
            unreadable.get()
        )

        // ---- 2. The export button, the way the field report's sites work ---
        // The blob is CREATED at click time, the anchor is dynamic, and both
        // are gone a moment later.
        evalString(
            "(function () { document.getElementById('rb-export').click(); return 'clicked'; })()"
        )

        val blobUrl = evalString("window.__blobUrl")
        if (blobUrl == null || !blobUrl.startsWith("blob:")) {
            fail(
                "the page never produced a blob: URL (got '$blobUrl'), " +
                    "so the read could not be attempted. Page state: ${diagnostics()}"
            )
            return
        }

        val latch = CountDownLatch(1)
        val body = AtomicReference<EngineDownloadStream?>(null)
        s.openDownloadStream(blobUrl) {
            body.set(it)
            latch.countDown()
        }
        assertTrue("openDownloadStream never answered", latch.await(60, TimeUnit.SECONDS))

        val download = body.get()
        if (download == null) {
            fail(
                "the engine could not read the page's blob: " +
                    "the bytes the page built were not handed back"
            )
            return
        }
        val bytes = download.stream.use { it.readBytes() }

        assertEquals("the bytes handed back are not the bytes the page built", payloadBytes, bytes.size)
        assertEquals(
            "the bytes handed back are not the bytes the page built",
            expectedChecksum(),
            checksum(bytes)
        )
        assertEquals(
            "the filename the page's anchor carried did not travel with the bytes",
            fileName,
            download.suggestedName
        )
        Unit
    }

    // ---- harness ----------------------------------------------------------

    /**
     * The page under test: an export button that — exactly the way real
     * export sites work — builds the blob, publishes its URL for the test to
     * read, and CLICKS a dynamic download anchor it removes in the same
     * breath, all AT CLICK TIME.
     *
     * The click-timing is the point, twice over. It is the realistic shape
     * (the field report's sites build the blob when the user presses
     * Export), and it is the one a provider WITHOUT document-start scripts
     * can serve: the engine's late fallback injection lands before the
     * first user click, so the ledger's `URL.createObjectURL` wrap is in
     * place by the time the button runs. A blob built at PARSE TIME is the
     * one shape an old provider cannot capture — the wrap loses that race
     * by design — which is why this page deliberately does not build one.
     *
     * The dynamic anchor is what makes this test the ledger's: at read time
     * the DOM scan finds no anchor (it is gone), so the filename can only
     * come from the name the click-time ledger recorded. On the pre-ledger
     * build this page's download came back nameless and the file landed as
     * `download-<millis>` -- the field report this pins. The click fires the
     * engine's download listener too, which no one answers here: harmless,
     * the read below is what the app would have done.
     */
    private fun page(): String = """
        <!DOCTYPE html>
        <html><body>
        <h1>ROOM-BLOB-DOWNLOAD-E2E</h1>
        <button id="rb-export">Export</button>
        <script>
          window.__blobUrl = null;
          document.getElementById('rb-export').addEventListener('click', function () {
            var N = $payloadBytes;
            var bytes = new Uint8Array(N);
            for (var i = 0; i < N; i++) bytes[i] = i % 251;
            window.__blobUrl = URL.createObjectURL(
              new Blob([bytes], { type: 'application/octet-stream' })
            );
            var a = document.createElement('a');
            a.href = window.__blobUrl;
            a.download = '$fileName';
            document.body.appendChild(a);
            a.click();
            a.remove();
          });
        </script>
        </body></html>
    """.trimIndent()

    /**
     * A one-shot answer about the page's script state, for the failure
     * message: what the document is, whether the ledger's and the date
     * picker's marks exist, and whether the native bridges are visible.
     * Read once, never retried — it is forensics, not an assertion. Built
     * from a parts array so every quoted piece is a whole Kotlin string —
     * the first draft's hand-joined fragments produced a JS quote that
     * never closed and answered "null" instead of the state it went for.
     */
    private fun diagnostics(): String {
        val probe = (
            "(function () {" +
                "var parts = [" +
                "'url=' + location.href," +
                "'state=' + document.readyState," +
                "'rbDl=' + typeof window.__rbDl," +
                "'rbDate=' + typeof window.__rbDatePick," +
                "'blob=' + typeof window.RoomBlob," +
                "'date=' + typeof window.RoomDatePick" +
                "];" +
                "return parts.join(' | ');})()"
            )
        val latch = CountDownLatch(1)
        val out = AtomicReference<String?>(null)
        session?.evaluateJs(probe) { value ->
            out.set(value)
            latch.countDown()
        }
        latch.await(5, TimeUnit.SECONDS)
        return out.get() ?: "unreachable"
    }

    private fun newSession(): EngineSession? {
        val profileId = ensureBoundProfile() ?: return null
        val profile = Profile(
            id = profileId,
            name = "Blob download",
            createdAt = System.currentTimeMillis()
        )
        var created: EngineSession? = null
        instrumentation.runOnMainSync {
            created = runCatching {
                ProfileEngine.createSession(targetContext, profile, "blob-download-e2e", false)
            }.getOrNull()
            created?.let { s ->
                // A real tab is attached; so is this one. The session keeps the
                // host alive, so nothing here needs to.
                s.attachTo(FrameLayout(targetContext))
            }
        }
        return created
    }

    private fun load(session: EngineSession) {
        val url = server.url("/export").toString()
        instrumentation.runOnMainSync { session.loadUri(url) }
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            if (session.url?.startsWith(url.substringBefore('?')) == true) return
            Thread.sleep(100)
        }
    }

    /**
     * Bind this process, or adopt the binding an earlier suite already made.
     *
     * The binding is once-per-process and irreversible, so whichever suite runs
     * first takes it and the rest reuse it rather than tripping the exclusivity
     * guard.
     */
    private fun ensureBoundProfile(): ProfileId? = runCatching {
        ProfileEngine.boundProfile()?.let { return@runCatching it }
        val id = ProfileId.new()
        if (ProfileEngine.bindProcessToProfile(id)) id else ProfileEngine.boundProfile()
    }.onFailure { e ->
        // A swallowed failure here surfaces later as a generic "no session",
        // which hides the root cause (usually: the provider was already up
        // before the first bind — see GoogleIdentityE2eTest's early bind).
        println("BlobDownload: ensureBoundProfile failed: $e")
    }.getOrNull()

    /** Evaluate [expression] until it yields a non-null string, or give up. */
    private fun evalString(expression: String, timeoutMs: Long = 30_000): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val latch = CountDownLatch(1)
            val result = AtomicReference<String?>(null)
            session?.evaluateJs(expression) { value ->
                result.set(value)
                latch.countDown()
            }
            if (latch.await(5, TimeUnit.SECONDS)) {
                val decoded = result.get()?.let { decode(it) }
                if (!decoded.isNullOrBlank() && decoded != "null") return decoded
            }
            Thread.sleep(200)
        }
        return null
    }

    private fun decode(json: String): String? = runCatching {
        when (val value = JSONTokener(json).nextValue()) {
            is String -> value
            else -> value?.toString()
        }
    }.getOrNull()

    private fun expectedChecksum(): Int {
        var sum = 0
        for (i in 0 until payloadBytes) sum = (sum + i % 251) % 1_000_003
        return sum
    }

    private fun checksum(bytes: ByteArray): Int {
        var sum = 0
        for (b in bytes) sum = (sum + (b.toInt() and 0xFF)) % 1_000_003
        return sum
    }
}
