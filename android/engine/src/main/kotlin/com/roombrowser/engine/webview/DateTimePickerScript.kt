package com.roombrowser.engine.webview

/**
 * The page-side half of the native field pickers, as a document-start
 * script.
 *
 * WHY THIS EXISTS (v1.0.231). Tapping `<input type="date">` did NOTHING:
 * Chromium's own picker shows an Android dialog whose window token comes
 * from the WebView's host context, and this engine's WebViews are created
 * with the APPLICATION context (they outlive activities on purpose — the
 * tab strip keeps sessions across activity recreation), which has no window
 * a dialog could attach to. The user's report: "aku klik malah ga muncul
 * apa2 ga bisa pilih tanggal". The fix does not change the WebView's context —
 * that context is load-bearing for the process model — it bridges the
 * activation out to the app layer, which owns a window: this script
 * reports the activation, the app shows a native dialog in the browser's
 * own activity, and the answer is written back into the field.
 *
 * THE SIX TYPES A DIALOG CAN SERVE (v1.0.232 widened the family from four):
 * `date`, `time`, `month`, `week`, `datetime-local` (the app chains a date
 * dialog into a time dialog for that one) and `color` (a RGB picker).
 * `week` used to be excluded because Android ships no week dialog — it is
 * served by the platform's DATE dialog and answered in the field's own
 * `YYYY-Www` wire format, which no Android dialog speaks natively and
 * this bridge therefore translates. `color` was dead for the same
 * windowless-dialog reason as `date` was.
 *
 * `<select>` TOO (v1.0.232). Chromium's select popup is an Android dialog
 * with the same window problem, so dropdowns were dead alongside the date
 * fields. The bridge carries the options inventory (value, label, selected,
 * disabled — the page's own order) to the host, which shows a list dialog;
 * the answer sets the field's choice the same eventful way. A `multiple`
 * select's answer is its chosen values joined on U+0000 — that field's
 * value is its options' selectedness, not a string — and disabled options
 * keep the state the page left them in, because they were never offered.
 *
 * HOW THE CLICK IS FOUND. A CAPTURE-phase listener at the document sees
 * every click before the page's own handlers run, so a page that redefines
 * its date widgets still cannot hide the activation. The target is the
 * composed path's first INPUT or SELECT, not `e.target`: a click inside a
 * WEB COMPONENT's shadow tree is retargeted to the HOST element, and a
 * color field's own swatch lives in an INTERNAL shadow tree, where
 * `composedPath()[0]` names the swatch, not the input that owns it. The
 * walk handles both directions. Readonly and disabled fields are left
 * alone — that is what they mean.
 *
 * `showPicker()`, TOO. Pages increasingly open these fields from their own
 * buttons via `HTMLInputElement.prototype.showPicker()` — which produces
 * no click event at all and, on this engine's windowless WebViews, opens
 * the same dead dialog. The prototype method is wrapped once per document:
 * for the six bridgeable types it routes to this bridge instead of the
 * native call, for everything else it steps through to the original.
 *
 * HOW THE ANSWER RETURNS. The native side runs `evaluateJavascript`, which
 * reaches the MAIN frame only — so the main frame owns [FORWARD] and walks
 * same-origin frames when the field lives in one (`contentWindow` of a
 * cross-origin frame throws on property access, is caught, and is skipped:
 * that boundary is the platform's). The frame that asked recognises its own
 * token; a stale token (a second activation answered first) is ignored.
 *
 * THE VALUE IS SET THE WAY A PAGE CAN SEE. The value goes through the
 * HTMLInputElement prototype's own value setter, then `input` and `change`
 * events fire, bubbling — which is the exact sequence a real browser edit
 * produces, and the sequence every framework (React, Vue, plain listeners)
 * is bound to. Setting `el.value = x` directly would also work visually and
 * notify nobody.
 *
 * SCOPE. Wrapped in [SignInHostGuard] like the engine's other page-world
 * scripts: this adds a document listener and a page-visible patch, and on a
 * Google sign-in host that surface is a self-inflicted anomaly. Sign-in
 * pages carry no date fields, so nothing is lost there.
 */
internal object DateTimePickerScript {

    /** The interface name the page calls: `window.RoomDatePick.pick(...)`. */
    const val INTERFACE = "RoomDatePick"

    /** The main-frame function the native side calls with the answer. */
    const val FORWARD = "__rbDateForward"

    const val SCRIPT = """
(function () {
  if (window.__rbDatePick) return;
  window.__rbDatePick = true;
  var field = null;
  var token = '';
  function typeOf(el) {
    try {
      if (!el || el.tagName !== 'INPUT' || el.disabled || el.readOnly) return null;
      var t = (el.getAttribute('type') || '').toLowerCase();
      if (t === 'date' || t === 'time' || t === 'month' || t === 'week' ||
          t === 'datetime-local' || t === 'color') return t;
      return null;
    } catch (e) { return null; }
  }
  function activate(el) {
    var t = typeOf(el);
    if (!t) return false;
    var iface = window.$INTERFACE;
    if (!iface || typeof iface.pick !== 'function') return false;
    field = el;
    window.__rbDateSeq = (window.__rbDateSeq || 0) + 1;
    token = window.__rbDateSeq + '.' + Math.random().toString(36).slice(2, 8);
    iface.pick(
      token, t, field.value || '',
      field.getAttribute('min') || '', field.getAttribute('max') || ''
    );
    return true;
  }
  function activateSelect(el) {
    try {
      // A size>1 or multiple select can render its options inline — a tap
      // then names the OPTION, so walk up to the select it belongs to.
      if (el && el.tagName === 'OPTION' && el.parentElement &&
          el.parentElement.tagName === 'SELECT') el = el.parentElement;
      if (!el || el.tagName !== 'SELECT' || el.disabled) return false;
      var iface = window.$INTERFACE;
      if (!iface || typeof iface.pickSelect !== 'function') return false;
      var opts = [];
      for (var i = 0; i < el.options.length; i++) {
        var o = el.options[i];
        opts.push({ v: o.value, l: o.text, s: o.selected, d: o.disabled });
      }
      if (!opts.length) return false;
      field = el;
      window.__rbDateSeq = (window.__rbDateSeq || 0) + 1;
      token = window.__rbDateSeq + '.' + Math.random().toString(36).slice(2, 8);
      var chosen = [];
      for (var j = 0; j < opts.length; j++) if (opts[j].s) chosen.push(opts[j].v);
      iface.pickSelect(
        token, !!el.multiple, chosen.join(String.fromCharCode(0)), JSON.stringify(opts)
      );
      return true;
    } catch (e) { return false; }
  }
  document.addEventListener('click', function (e) {
    try {
      // The composed path is WALKED for the first input or select, not just
      // read at [0]: a color field's own swatch lives in an INTERNAL shadow
      // tree, so path[0] is the swatch element and not the input that owns
      // it — and a web component's click is retargeted the other way, to
      // the host. The walk covers both.
      var path = (e.composedPath ? e.composedPath() : []) || [];
      var target = e.target;
      for (var i = 0; i < path.length; i++) {
        var n = path[i];
        if (n && (n.tagName === 'INPUT' || n.tagName === 'SELECT')) {
          target = n;
          break;
        }
      }
      // When THIS bridge takes the activation, the click's default action —
      // Chromium's own picker — must not also run. On a windowless WebView
      // that is not merely a dead dialog: a color field's own picker
      // SEGFAULTS the whole app in libwebviewchromium (proven on the CI
      // emulator, WebView 83, with the tapped color sitting in a register
      // of the crash dump). preventDefault keeps the page's own listeners
      // (this is capture phase, not stopPropagation) and hands the
      // activation to the app's dialog alone.
      var took = activateSelect(target) || activate(target);
      if (took) e.preventDefault();
    } catch (err) {}
  }, true);
  try {
    var proto = window.HTMLInputElement && window.HTMLInputElement.prototype;
    if (proto && typeof proto.showPicker === 'function' && !proto.__rbShowPicker) {
      var nativeShowPicker = proto.showPicker;
      proto.showPicker = function () {
        try {
          if (activate(this)) return;
        } catch (err) {}
        return nativeShowPicker.apply(this, arguments);
      };
      proto.__rbShowPicker = true;
    }
  } catch (e2) {}
  window.__rbDateDeliver = function (which, value) {
    try {
      if (String(which) !== String(token) || !field || !field.isConnected) return false;
      if (value === null) return true;
      if (field.tagName === 'SELECT' && field.multiple) {
        // A multiple select's value is its OPTIONS' selectedness, not a
        // string: the answer is the chosen values joined on U+0000, and
        // disabled options keep the state the page left them in — they were
        // never offered.
        var picked = value.split(String.fromCharCode(0));
        for (var k = 0; k < field.options.length; k++) {
          var o = field.options[k];
          if (o.disabled) continue;
          o.selected = picked.indexOf(o.value) >= 0;
        }
      } else {
        var desc = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(field), 'value');
        if (desc && desc.set) desc.set.call(field, value); else field.value = value;
      }
      field.dispatchEvent(new Event('input', { bubbles: true }));
      field.dispatchEvent(new Event('change', { bubbles: true }));
      return true;
    } catch (e) { return false; }
  };
  if (window === window.top) {
    window.$FORWARD = function (which, value) {
      if (window.__rbDateDeliver(which, value)) return true;
      try {
        var frames = document.querySelectorAll('iframe');
        for (var i = 0; i < frames.length; i++) {
          try {
            var w = frames[i].contentWindow;
            if (w && w.__rbDateDeliver && w.__rbDateDeliver(which, value)) return true;
          } catch (e) {}
        }
      } catch (e) {}
      return false;
    };
  }
})();
"""

    /**
     * The JavaScript the native side runs to hand a picked value back:
     * forward into the frame that asked, if it is still on the page.
     */
    fun deliverScript(token: String, value: String?): String {
        val answer = if (value == null) "null" else stringLiteral(value)
        return "window.$FORWARD && window.$FORWARD(${stringLiteral(token)}, $answer);"
    }

    private fun stringLiteral(value: String): String = buildString {
        append('"')
        value.forEach { c ->
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '<' -> append("\\u003c")
                '>' -> append("\\u003e")
                '&' -> append("\\u0026")
                else -> append(c)
            }
        }
        append('"')
    }
}
