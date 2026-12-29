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
    fun all_six_dialog_servable_types_are_answered() {
        // `week` and `color` joined the family in v1.0.232: `week` is served
        // by the date dialog and answered in its own `YYYY-Www` wire form,
        // `color` by an RGB picker — both were dead fields before, exactly
        // like `date` was.
        assertThat(script).contains("t === 'date' || t === 'time' || t === 'month' || t === 'week' ||")
        assertThat(script).contains("t === 'datetime-local' || t === 'color')")
    }

    @Test
    fun a_click_inside_a_shadow_tree_names_the_field_not_its_host() {
        // A web component's click is retargeted to the HOST element, and a
        // color field's own swatch lives in an INTERNAL shadow tree where
        // path[0] is the swatch, not the input that owns it — so the
        // composed path is WALKED for the first input or select, which
        // covers both directions.
        assertThat(script).contains("e.composedPath ? e.composedPath() : []")
        assertThat(script).contains("n.tagName === 'INPUT' || n.tagName === 'SELECT'")
    }

    @Test
    fun a_taken_activation_cancels_the_clicks_own_default_action() {
        // Chromium's own picker must not also run when this bridge serves
        // the tap. On a windowless WebView a color field's own picker does
        // not die silently — it SEGFAULTS the whole app inside
        // libwebviewchromium (the CI e2e caught it, with the tapped color
        // in a register of the crash dump). Capture-phase preventDefault
        // cancels only the default; the page's own listeners still run.
        assertThat(script).contains("var took = activateSelect(target) || activate(target);")
        assertThat(script).contains("if (took) e.preventDefault();")
    }

    @Test
    fun showPicker_is_wrapped_into_the_bridge_for_the_six_types() {
        // Pages open fields from their own buttons via showPicker(), which
        // produces no click at all — so the prototype method itself routes
        // bridgeable types here and steps through to the native call for the
        // rest. The guard keeps a second injection from double-wrapping.
        assertThat(script).contains("proto.showPicker = function () {")
        assertThat(script).contains("if (activate(this)) return;")
        assertThat(script).contains("return nativeShowPicker.apply(this, arguments);")
        assertThat(script).contains("!proto.__rbShowPicker")
    }

    @Test
    fun a_select_dropdown_is_bridged_with_its_own_inventory() {
        // Chromium's select popup is a dialog with the same windowless
        // problem, so a dropdown is activated through its own entry: the
        // options travel as JSON (value, label, selected, disabled) and the
        // current choice as the U+0000 join for a multiple select.
        assertThat(script).contains("function activateSelect(el)")
        assertThat(script).contains("el.tagName !== 'SELECT' || el.disabled")
        assertThat(script).contains("iface.pickSelect(")
        assertThat(script).contains("JSON.stringify(opts)")
        assertThat(script).contains("chosen.join(String.fromCharCode(0))")
    }

    @Test
    fun a_multiple_selects_answer_sets_options_not_the_value() {
        // A multi-select field's value is its options' selectedness, not a
        // string — the answer is split on U+0000 and applied per option, and
        // a disabled option keeps the state the page left it in (it was
        // never offered).
        assertThat(script).contains("field.tagName === 'SELECT' && field.multiple")
        assertThat(script).contains("picked.indexOf(o.value) >= 0")
        assertThat(script).contains("if (o.disabled) continue;")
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
