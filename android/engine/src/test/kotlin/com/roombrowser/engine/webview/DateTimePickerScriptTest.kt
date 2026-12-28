package com.roombrowser.engine.webview

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The date/time picker activation script, pinned as text.
 *
 * Tapping a date field used to do nothing: Chromium's picker is a dialog,
 * and this engine's WebViews hold no window a dialog could attach to. The
 * script bridges the tap out to the app layer, which owns an activity; the
 * answer comes back through [DateTimePickerScript.deliverScript]. Both ends
 * are plain strings with no compiler watching, so the agreement is pinned
 * here.
 */
class DateTimePickerScriptTest {

    private val script = DateTimePickerScript.SCRIPT

    @Test
    fun the_click_is_caught_in_the_capture_phase() {
        // Before the page's own handlers, so a page that redefines its
        // widgets cannot hide the activation.
        assertThat(script).contains("document.addEventListener('click', function (e) {")
        assertThat(script).contains(", true);")
    }

    @Test
    fun only_the_four_dialog_servable_types_are_answered() {
        assertThat(script).contains("t === 'date' || t === 'time' || t === 'month' || t === 'datetime-local'")
        // `week` has no Android dialog: it is not in the list.
        assertThat(script).doesNotContain("'week'")
    }

    @Test
    fun readonly_and_disabled_fields_are_left_alone() {
        // That is what they mean: no dialog, no value change.
        assertThat(script).contains("el.disabled || el.readOnly")
    }

    @Test
    fun the_activation_carries_the_fields_own_state() {
        // The type travels so the app knows which dialog; the value, min and
        // max travel so the dialog opens where the field is.
        assertThat(script).contains("iface.pick(")
        assertThat(script).contains("field.value || ''")
        assertThat(script).contains("field.getAttribute('min') || ''")
        assertThat(script).contains("field.getAttribute('max') || ''")
    }

    @Test
    fun the_answer_is_written_through_the_prototypes_own_setter() {
        // Setting `el.value = x` directly writes the value and notifies no
        // listener; the prototype's setter plus input and change events is
        // the exact sequence a real browser edit produces.
        assertThat(script).contains("Object.getOwnPropertyDescriptor(Object.getPrototypeOf(field), 'value')")
        assertThat(script).contains("desc.set.call(field, value)")
        assertThat(script).contains("new Event('input', { bubbles: true })")
        assertThat(script).contains("new Event('change', { bubbles: true })")
    }

    @Test
    fun a_stale_answer_cannot_write_to_a_newer_field() {
        // The token correlates the answer with the activation; an answer
        // that arrives after a second tap belongs to a dead field.
        assertThat(script).contains("String(which) !== String(token)")
        assertThat(script).contains("!field.isConnected")
    }

    @Test
    fun the_main_frame_forwards_answers_into_frames() {
        // evaluateJavascript reaches the main frame only, and the field may
        // live in a same-origin iframe; cross-origin frames throw on
        // property access and are skipped by the per-frame try.
        assertThat(script).contains("window === window.top")
        assertThat(script).contains("frames[i].contentWindow")
        assertThat(script).contains("w.__rbDateDeliver(which, value)")
    }

    @Test
    fun a_delivered_value_writes_the_literal_the_forwarder_expects() {
        val delivered = DateTimePickerScript.deliverScript("3.abc", "2026-12-28")
        assertThat(delivered)
            .isEqualTo(
                "window.__rbDateForward && window.__rbDateForward(\"3.abc\", \"2026-12-28\");"
            )
    }

    @Test
    fun a_dismissed_pick_is_delivered_as_null_not_as_an_empty_string() {
        // An empty string is a value (it clears the field); null is "the
        // user cancelled", and the page-side script leaves the field alone.
        val dismissed = DateTimePickerScript.deliverScript("3.abc", null)
        assertThat(dismissed)
            .isEqualTo("window.__rbDateForward && window.__rbDateForward(\"3.abc\", null);")
    }

    @Test
    fun a_value_cannot_break_out_of_its_literal() {
        // The value is written back through the same escaping the reader
        // scripts use: a quote in it must not end the literal.
        val hostile = DateTimePickerScript.deliverScript("t", "a\"b</script>")
        assertThat(hostile).doesNotContain("</script>")
        assertThat(hostile).contains("\\u003c")
    }
}
