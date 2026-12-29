package com.roombrowser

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

/**
 * Every field picker and script dialog, driven through the real UI.
 *
 * The page under test is served by MockWebServer and carries one HUGE field
 * (the tap target — a fixed mid-screen touch must land in it the same way
 * the macro pick tests' target div works), a mirror that names the field's
 * `input`/`change` events, and three buttons that call `alert()`,
 * `confirm()` and `prompt()`.
 *
 * WHY THE MIRROR IS THE ASSERTION, not the dialog: the dialog appearing
 * proves the tap was bridged out of the WebView, but only the mirror proves
 * the ANSWER came back — the engine's page-side script writes the value
 * through the HTMLInputElement prototype's own setter and fires `input` and
 * `change`, which is the sequence every page framework is bound to. A
 * build where the dialog shows and the value never lands would pass a
 * dialog-only check and fail the field report again.
 *
 * WHY THE FIELD PRESETS: every dialog must open on the field's own value
 * and answer it back unchanged, so the expected strings are fixtures, not
 * wall-clock reads — a `time` dialog asserting "now" could tick a minute
 * mid-test and a `date` one could cross midnight.
 *
 * WHY `js_dialogs_answer_and_unblock_the_page` waits for the MIRROR after
 * closing the alert: `alert()` BLOCKS the page's script. The mirror line
 * runs after it, so "GOT:alert-done" arriving is the proof the call was
 * actually answered — not merely dismissed visually.
 *
 * ONE RELAUNCH ON PURPOSE (the MacroPick lesson): the engine restores the
 * profile's last tabs, and in a shared-emulator suite those can be dead
 * `localhost` pages from earlier tests' servers; the retry relaunch with
 * CLEAR_TASK sidesteps a starved cold start (CI 52466674120).
 */
@RunWith(AndroidJUnit4::class)
class FieldPickersE2eTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device: UiDevice = UiDevice.getInstance(instrumentation)
    private val targetContext = instrumentation.targetContext

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        E2eDeterminism.suppressOrganicNetworkWarnings()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = (request.path ?: "").substringBefore('?')
                return if (path.startsWith("/fields/")) page(path.removePrefix("/fields/"))
                else MockResponse().setResponseCode(404)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** The select variants' field HTML — a select's value is options, not a
     * string, so these carry the whole field instead of a type/value pair. */
    private val singleSelect = """
        <select id="f">
          <option value="1">S-ONE</option>
          <option value="2" selected>S-TWO</option>
          <option value="3">S-THREE</option>
        </select>
    """.trimIndent()

    private val multiSelect = """
        <select id="f" multiple>
          <option value="1">M-ONE</option>
          <option value="2" selected>M-TWO</option>
          <option value="3">M-THREE</option>
        </select>
    """.trimIndent()

    /**
     * The color variant's field — a GIANT DIV carrying the input. The CI
     * emulator's WebView 83 renders a color input far smaller than its CSS
     * box (the other field types fill theirs), so the fixed mid-screen tap
     * can land on empty body. The div forwards its taps to the field with a
     * guarded `f.click()` — the activation listener catches synthetic
     * clicks exactly like real ones — and skips the forward when the tap
     * already landed on the field itself, which would only double-fire.
     */
    private val colorField = """
        <div id="wrap" onclick="var f = document.getElementById('f'); if (event.target !== f) f.click();"
             style="position:absolute; left:0; top:0; width:100%; height:55%; border:4px solid #888;">
          <input id="f" type="color" value="#336699"
                 style="position:absolute; left:0; top:0; width:100%; height:100%; font-size:28px;">
        </div>
    """.trimIndent()

    /** The tap target per variant: the input's HTML type and its preset
     * value — fixtures, so the dialogs are deterministic. */
    private val fields = mapOf(
        "date" to ("date" to "2026-03-09"),
        "month" to ("month" to "2026-07"),
        "week" to ("week" to "2026-W23"),
        "time" to ("time" to "09:05"),
        "datetime" to ("datetime-local" to "2026-03-09T09:05"),
        "color" to (colorField to ""),
        "select" to (singleSelect to ""),
        "selectmulti" to (multiSelect to ""),
    )

    /**
     * The page under test. The field fills the top 55% of the viewport so a
     * mid-screen tap cannot miss it; the mirror (the assertion surface) and
     * the three script-dialog buttons sit below it, all visible.
     */
    private fun page(variant: String): MockResponse {
        val (first, second) = fields[variant] ?: return MockResponse().setResponseCode(404)
        // The giant tap-target styling every variant's field carries — a
        // fixed mid-screen touch must land in it (the MacroPick pattern).
        val style = "position:absolute; left:0; top:0; width:100%; height:55%; " +
            "font-size:28px; border:4px solid #888;"
        // A pair carrying full field HTML is a select variant; the rest are
        // `<input type value>` pairs.
        val fieldHtml =
            if (first.startsWith("<")) first.replace("<select id=\"f\"", "<select id=\"f\" style=\"$style\"")
            else "<input id=\"f\" type=\"$first\" value=\"$second\" style=\"$style\">"
        val marker = "ROOM-E2E-PICKERS-$variant"
        val body = """
            <!DOCTYPE html><html><head>
            <meta name="viewport" content="width=device-width, initial-scale=1">
            </head><body style="font-size:24px; margin:0;">
            __FIELD__
            <div id="mirror" style="position:absolute; left:2%; top:58%; width:96%;
                 font-size:28px;">__MARKER__</div>
            <div style="position:absolute; left:2%; top:70%; width:96%;">
              <button id="ba" style="font-size:24px; margin:4px; padding:14px;">ALERT-BTN</button><button
                  id="bc" style="font-size:24px; margin:4px; padding:14px;">CONFIRM-BTN</button><button
                  id="bp" style="font-size:24px; margin:4px; padding:14px;">PROMPT-BTN</button>
            </div>
            <script>
              var f = document.getElementById('f');
              function mirror(s) { document.getElementById('mirror').textContent = s; }
              function fieldText() {
                if (f.tagName === 'SELECT' && f.multiple) {
                  var vs = [];
                  for (var i = 0; i < f.options.length; i++) {
                    if (f.options[i].selected) vs.push(f.options[i].value);
                  }
                  return vs.join('|');
                }
                return f.value;
              }
              ['input', 'change'].forEach(function (n) {
                f.addEventListener(n, function () { mirror('GOT:' + fieldText()); });
              });
              document.getElementById('ba').addEventListener('click', function () {
                window.alert('E2E ALERT TEXT'); mirror('GOT:alert-done');
              });
              document.getElementById('bc').addEventListener('click', function () {
                mirror('GOT:confirm-' + window.confirm('E2E CONFIRM?'));
              });
              document.getElementById('bp').addEventListener('click', function () {
                mirror('GOT:prompt-' + window.prompt('E2E PROMPT?', 'def'));
              });
            </script>
            </body></html>
        """.trimIndent()
        return MockResponse()
            .setHeader("Content-Type", "text/html; charset=utf-8")
            .setBody(
                body
                    .replace("__FIELD__", fieldHtml)
                    .replace("__MARKER__", marker)
            )
    }

    // ---------- harness (the proven MacroPick patterns) --------------------

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return true
            android.os.SystemClock.sleep(250)
        }
        return condition()
    }

    /** Cold-starts the engine on the variant's page; one relaunch on a starved
     * first attempt (dead restored tabs on the shared emulator). */
    private fun openEngineOnFieldsPage(variant: String): Boolean {
        for (attempt in 1..2) {
            val url = server.url("/fields/$variant").toString()
            targetContext.startActivity(
                Intent()
                    .setClassName(targetContext.packageName, "com.roombrowser.browser.BrowserActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra("com.roombrowser.extra.INITIAL_URL", url)
            )
            if (waitUntil(30_000) { device.hasObject(By.text("ROOM-E2E-PICKERS-$variant")) }) {
                device.waitForIdle(800)
                return true
            }
        }
        return false
    }

    /** The mid-screen touch on the giant field — the real activation. */
    private fun tapField() {
        device.click(device.displayWidth / 2, device.displayHeight / 2)
    }

    private fun dialogOk() {
        val ok = device.wait(Until.findObject(By.text("OK")), 10_000)
        assertTrue("The picker dialog must offer OK", ok != null)
        ok!!.click()
    }

    private fun tap(text: String) {
        val node = device.wait(Until.findObject(By.text(text)), 8_000)
        assertTrue("The page must offer $text", node != null)
        node!!.click()
    }

    private fun clickByDesc(desc: String) {
        val node = device.wait(Until.findObject(By.desc(desc)), 8_000)
        assertTrue("The dialog button must exist ($desc)", node != null)
        node!!.click()
    }

    private fun assertMirror(expected: String) {
        assertTrue(
            "The field's answer must reach the page's own listeners ($expected)",
            device.wait(Until.hasObject(By.text("GOT:$expected")), 10_000)
        )
    }

    // ---------- the fields --------------------------------------------------

    @Test
    fun date_answers_in_the_fields_wire_format() {
        assertTrue("Fields page must be loaded", openEngineOnFieldsPage("date"))
        tapField()
        dialogOk()
        assertMirror("2026-03-09")
    }

    @Test
    fun month_answers_in_the_fields_wire_format() {
        assertTrue("Fields page must be loaded", openEngineOnFieldsPage("month"))
        tapField()
        dialogOk()
        assertMirror("2026-07")
    }

    @Test
    fun week_answers_in_the_fields_iso_week_wire_format() {
        // The value is `YYYY-Www`; the platform's date dialog opens on that
        // week's Monday (2026-W23 -> June 1) and the answer is translated
        // back — no Android dialog speaks weeks natively.
        assertTrue("Fields page must be loaded", openEngineOnFieldsPage("week"))
        tapField()
        dialogOk()
        assertMirror("2026-W23")
    }

    @Test
    fun time_answers_in_the_fields_wire_format() {
        assertTrue("Fields page must be loaded", openEngineOnFieldsPage("time"))
        tapField()
        dialogOk()
        assertMirror("09:05")
    }

    @Test
    fun datetime_local_chains_the_date_dialog_into_the_time_dialog() {
        // Both stages open on the field's own value, so the combined answer
        // is the preset back unchanged.
        assertTrue("Fields page must be loaded", openEngineOnFieldsPage("datetime"))
        tapField()
        dialogOk()
        device.waitForIdle(1_500)
        dialogOk()
        assertMirror("2026-03-09T09:05")
    }

    @Test
    fun color_answers_in_the_fields_hex_wire_format() {
        // The app's own RGB dialog: the sliders open on the parsed preset and
        // OK answers the same channels back as `#rrggbb`.
        assertTrue("Fields page must be loaded", openEngineOnFieldsPage("color"))
        tapField()
        dialogOk()
        assertMirror("#336699")
    }

    @Test
    fun select_dropdown_answers_the_tapped_option() {
        // Chromium's select popup is a dialog with the same windowless
        // problem as the date fields — dead on this engine's WebViews. The
        // bridge shows a list; a tap on an item CHOOSES it (one tap, no OK
        // step — the platform pattern).
        assertTrue("Fields page must be loaded", openEngineOnFieldsPage("select"))
        tapField()
        val item = device.wait(Until.findObject(By.text("S-THREE")), 10_000)
        assertTrue("The dropdown must list the page's options", item != null)
        item!!.click()
        assertMirror("3")
    }

    @Test
    fun select_multiple_answers_every_checked_option() {
        // A multi-select's value is its options' selectedness: the mirror
        // joins the chosen values with '|' in the PAGE's own order, which
        // is what proves every checkbox reached the field. The page preset
        // selects option 2, so the flow unchecks it (a checkbox dialog can
        // both add and drop) and checks 1 and 3.
        assertTrue("Fields page must be loaded", openEngineOnFieldsPage("selectmulti"))
        tapField()
        for (label in listOf("M-TWO", "M-THREE", "M-ONE")) {
            val item = device.wait(Until.findObject(By.text(label)), 10_000)
            assertTrue("The dropdown must list $label", item != null)
            item!!.click()
        }
        dialogOk()
        assertMirror("1|3")
    }

    // ---------- the script dialogs -------------------------------------------

    @Test
    fun js_dialogs_answer_and_unblock_the_page() {
        assertTrue("Fields page must be loaded", openEngineOnFieldsPage("date"))

        // alert(): shows the page's message, and Close ANSWERS it — the
        // mirror line after alert() only runs once the call is settled.
        tap("ALERT-BTN")
        assertTrue(
            "alert() must show the page's message",
            device.wait(Until.hasObject(By.text("E2E ALERT TEXT")), 8_000)
        )
        val close = device.wait(Until.findObject(By.text("Close")), 8_000)
        assertTrue("The alert must offer Close", close != null)
        close!!.click()
        assertMirror("alert-done")

        // confirm(): OK answers true, Cancel answers false.
        tap("CONFIRM-BTN")
        clickByDesc("js_dialog_ok")
        assertMirror("confirm-true")
        tap("CONFIRM-BTN")
        clickByDesc("js_dialog_cancel")
        assertMirror("confirm-false")

        // prompt(): OK answers the field's own default, Cancel answers null.
        // The default is the asserted fixture — UiAutomator's setText
        // updates the accessibility text, not the Compose state, so typing
        // is not this test's to assert; the bridge's job is carrying the
        // dialog's answer, and "def" arriving whole proves exactly that.
        tap("PROMPT-BTN")
        val input = device.wait(Until.findObject(By.desc("js_prompt_input")), 8_000)
        assertTrue("prompt() must offer a response field", input != null)
        clickByDesc("js_dialog_ok")
        assertMirror("prompt-def")
        tap("PROMPT-BTN")
        clickByDesc("js_dialog_cancel")
        assertMirror("prompt-null")
    }
}
