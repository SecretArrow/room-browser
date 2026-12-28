package com.roombrowser.engine.webview

/**
 * The page-side half of the native date/time pickers, as a document-start
 * script.
 *
 * WHY THIS EXISTS (v1.0.231). Tapping `<input type="date">` did NOTHING:
 * Chromium's own picker shows an Android dialog whose window token comes
 * from the WebView's host context, and this engine's WebViews are created
 * with the APPLICATION context (they outlive activities on purpose — the
 * tab strip keeps sessions across activity recreation), which has no window
 * a dialog can attach to. The user's report: "aku klik malah ga muncul apa2
 * ga bisa pilih tanggal". The fix does not change the WebView's context —
 * that context is load-bearing for the process model — it bridges the click
 * out to the app layer, which owns a window: this script reports the
 * activation, the app shows a native [android.app.DatePickerDialog] /
 * [android.app.TimePickerDialog] in the browser's own activity, and the
 * answer is written back into the field.
 *
 * HOW THE CLICK IS FOUND. A CAPTURE-phase listener at the document sees
 * every click before the page's own handlers run, so a page that redefines
 * its date widgets still cannot hide the activation. The four input types a
 * native dialog can serve are answered: `date`, `time`, `month`,
 * `datetime-local` (the app chains a date dialog into a time dialog for
 * that one). `week` has no Android dialog; it is left alone. Readonly and
 * disabled fields are left alone — that is what they mean.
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
 * scripts: this adds a document listener and a page-visible global, and on a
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
      if (t === 'date' || t === 'time' || t === 'month' || t === 'datetime-local') return t;
      return null;
    } catch (e) { return null; }
  }
  document.addEventListener('click', function (e) {
    try {
      var t = typeOf(e.target);
      if (!t) return;
      var iface = window.$INTERFACE;
      if (!iface || typeof iface.pick !== 'function') return;
      field = e.target;
      window.__rbDateSeq = (window.__rbDateSeq || 0) + 1;
      token = window.__rbDateSeq + '.' + Math.random().toString(36).slice(2, 8);
      iface.pick(
        token, t, field.value || '',
        field.getAttribute('min') || '', field.getAttribute('max') || ''
      );
    } catch (err) {}
  }, true);
  window.__rbDateDeliver = function (which, value) {
    try {
      if (String(which) !== String(token) || !field || !field.isConnected) return false;
      if (value === null) return true;
      var desc = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(field), 'value');
      if (desc && desc.set) desc.set.call(field, value); else field.value = value;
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
