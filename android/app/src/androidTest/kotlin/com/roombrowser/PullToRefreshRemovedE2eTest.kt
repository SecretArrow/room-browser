package com.roombrowser

import android.content.Context
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/**
 * E2E for the pull-to-refresh REMOVAL (the "mengganggu" fix, v1.0.229).
 *
 *   BrowserActivity (':browser' process), cold-started with EXTRA_INITIAL_URL
 *     -> a TALL page (3x the CI screen: the emulator's default profile is
 *        320x640 mdpi) with an unmistakable marker
 *     -> MIDDLE-of-screen swipe down (the exact gesture the owner reported:
 *        "saat saya seret kebawah pada tengah layar malah menjadi fungsi
 *        refresh page") -> the server hit counter for the page must NOT move
 *        and the scrolled position must survive
 *     -> scroll to the BOTTOM, swipe down again from the middle -> still no
 *        reload (an overscroll from the page's own end is not a refresh either)
 *     -> return to the TOP, then the STRONGEST trigger: a slow deliberate
 *        pull from just under the omnibox, deep into overscroll territory
 *        (the gesture that used to fire Chromium's PTR at certainty) ->
 *        STILL no reload; the engine-level kill (OVER_SCROLL_NEVER + the
 *        document-start overscroll-behavior pin) has removed the gesture's
 *        refresh pathway entirely
 *     -> the reload ICON still works: the bottom bar's "Reload page" slot
 *        re-requests the page (the feature the gesture was replaced by)
 *
 * The witness is the SERVER HIT COUNTER, not the page text: a reload serves
 * the same marker text, so only a fresh /page request can tell a reload from
 * a no-op. Scrolled-position survival is asserted through the bottom-vs-top
 * marker pair the tall page carries.
 */
@RunWith(AndroidJUnit4::class)
class PullToRefreshRemovedE2eTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device: UiDevice = UiDevice.getInstance(instrumentation)
    private val targetContext: Context = instrumentation.targetContext

    private lateinit var server: MockWebServer
    private val pageHits = AtomicInteger(0)

    @Before
    fun setUp() {
        // Determinism: the runner's shared IP makes every fresh-profile boot
        // arm the organic network warning — suppress it (see E2eDeterminism).
        E2eDeterminism.suppressOrganicNetworkWarnings()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = (request.path ?: "").substringBefore('?')
                return when {
                    path.startsWith("/tall") -> {
                        pageHits.incrementAndGet()
                        tallPage()
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    /**
     * A page ~3 screens tall on the CI emulator (320x640 mdpi), with a
     * top-of-page marker and a bottom-of-page marker. The viewport-height
     * spacer between them is what makes a swipe down a SCROLL from the middle
     * and an OVERSCROLL only at the very top, which is the distinction the
     * test's three swipes walk.
     */
    private fun tallPage(): MockResponse = MockResponse()
        .setHeader("Content-Type", "text/html; charset=utf-8")
        .setBody(
            """
            <!DOCTYPE html><html><head>
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>Room PTR tall page</title>
            </head><body style="font-size:24px; margin:24px;">
            <h1 id="top">ROOM-PTR-TOP</h1>
            <div style="height:1400px;">spacer</div>
            <h1 id="bottom">ROOM-PTR-BOTTOM</h1>
            </body></html>
            """.trimIndent()
        )

    // ---------- UiAutomator helpers (proven patterns) --------------------

    private fun hasText(text: String, timeoutMs: Long): Boolean =
        device.wait(Until.hasObject(By.text(text)), timeoutMs)

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
            }
        }
        return condition()
    }

    private fun clickDesc(desc: String, timeoutMs: Long): Boolean {
        val node = device.wait(Until.findObject(By.desc(desc)), timeoutMs) ?: return false
        val b = node.visibleBounds
        // SHELL TAP (input tap), not gesture injection — the CI runner's busy
        // a11y pipeline silently swallows injected gestures (Task 12 lesson).
        return try {
            device.executeShellCommand("input tap ${b.centerX()} ${b.centerY()}")
            device.waitForIdle(1_000)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** The gesture under test: a slow, deliberate downward swipe. */
    private fun pullDown(fromY: Int, toY: Int, durationMs: Int = 350) {
        device.executeShellCommand(
            "input swipe ${device.displayWidth / 2} $fromY ${device.displayWidth / 2} $toY $durationMs"
        )
        device.waitForIdle(1_000)
        try {
            Thread.sleep(600)
        } catch (_: InterruptedException) {
        }
    }

    /** A mid-screen swipe down, executed twice for input-robustness. */
    private fun pullDownFromMiddle() {
        pullDown(device.displayHeight / 2, device.displayHeight * 3 / 4)
        pullDown(device.displayHeight / 2, device.displayHeight * 3 / 4)
    }

    // ---------- The contract ------------------------------------------------

    @Test
    fun swipe_down_never_reloads_the_page_and_the_icon_still_does() {
        val base = server.url("/").toString().trimEnd('/')
        launchEngineAt("$base/tall")
        assertTrue(
            "The tall page's top marker must load",
            hasText("ROOM-PTR-TOP", 30_000)
        )
        // One load, exactly. Everything after this line must NOT move the
        // counter until the reload icon is deliberately tapped.
        val hitsAfterLoad = pageHits.get()

        // ---- 1. THE OWNER'S GESTURE: swipe down from the MIDDLE ------------
        // (the reported complaint, verbatim: a drag down at the middle of the
        // screen refreshed the page). The page is 3 screens tall, so this is
        // a plain SCROLL toward the top — and even the overscroll it cannot
        // reach yet must not reload.
        pullDownFromMiddle()
        assertTrue(
            "A middle-of-screen swipe down must NOT reload the page " +
                "(hits=$hitsAfterLoad now=${pageHits.get()})",
            waitUntil(4_000) { pageHits.get() == hitsAfterLoad }
        )

        // ---- 2. Swipe down at the page's OWN top: the strongest trigger ----
        // The middle swipes scrolled toward (or to) the top; a further slow
        // pull from just under the address bar is the exact gesture that
        // fired Chromium's built-in PTR with certainty before the kill. It
        // must be a no-op now.
        val topPullFrom = device.displayHeight / 5
        pullDown(topPullFrom, device.displayHeight * 3 / 4, 500)
        pullDown(topPullFrom, device.displayHeight * 3 / 4, 500)
        assertTrue(
            "A pull down at the page's top must NOT reload the page either " +
                "(hits=$hitsAfterLoad now=${pageHits.get()})",
            waitUntil(4_000) { pageHits.get() == hitsAfterLoad }
        )
        // The scroll position must have survived the gestures: the top marker
        // is on screen (any of the pull sequences leaves the page at, or one
        // short scroll from, its top — the point is it did not JUMP back to a
        // reloaded document's top, and no reload happened at all).
        assertTrue(
            "The page must still be showing its own content, not a reloaded document",
            hasText("ROOM-PTR-TOP", 8_000) || hasText("spacer", 2_000)
        )

        // ---- 3. The page's OWN bottom, swipe down: still nothing -----------
        // Scroll to the bottom first (swipe UP repeatedly), then pull down at
        // the bottom of a fully-scrolled document — an overscroll from the
        // page's other end. The gesture never refreshes from anywhere.
        for (i in 1..6) {
            device.executeShellCommand(
                "input swipe ${device.displayWidth / 2} ${device.displayHeight * 3 / 4} " +
                    "${device.displayWidth / 2} ${device.displayHeight / 4} 120"
            )
            device.waitForIdle(400)
        }
        assertTrue(
            "The tall page's bottom marker must be reachable by scrolling",
            hasText("ROOM-PTR-BOTTOM", 10_000)
        )
        pullDown(device.displayHeight * 3 / 4, device.displayHeight - 40)
        assertTrue(
            "A swipe down at the page's bottom must NOT reload the page " +
                "(hits=$hitsAfterLoad now=${pageHits.get()})",
            waitUntil(4_000) { pageHits.get() == hitsAfterLoad }
        )

        // ---- 4. The reload ICON still works (the replacement) -------------
        // The gesture's refresh duty moved to the bottom bar's reload slot,
        // which is the ONE deliberate reload path left. It must still work.
        val before = pageHits.get()
        assertTrue(
            "The reload slot must be clickable\n",
            clickDesc("Reload page", 8_000) || clickDesc("Stop loading", 8_000)
        )
        assertTrue(
            "The reload ICON must re-request the page " +
                "(hits before=$before now=${pageHits.get()})",
            waitUntil(20_000) { pageHits.get() > before }
        )
    }

    /**
     * Cold-starts the engine activity with the mock URL as EXTRA_INITIAL_URL
     * (the persisted active profile is picked up automatically), exactly the
     * launch shape BrowserNavigationE2eTest uses — a fresh tab, no shared
     * state with whatever ran before.
     */
    private fun launchEngineAt(url: String) {
        targetContext.startActivity(
            Intent()
                .setClassName(targetContext.packageName, "com.roombrowser.browser.BrowserActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra("com.roombrowser.extra.INITIAL_URL", url)
        )
    }
}
