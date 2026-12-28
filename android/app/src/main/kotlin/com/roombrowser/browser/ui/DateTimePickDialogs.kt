package com.roombrowser.browser.ui

import android.app.Activity
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.DialogInterface
import com.roombrowser.browser.BrowserViewModel
import java.util.Calendar

/**
 * The native pickers behind the page's date/time fields.
 *
 * WHY THIS LAYER EXISTS. Tapping `<input type="date">` in this browser used
 * to do nothing: Chromium's picker is an Android dialog that needs a window
 * token from its host, and this app's WebViews are created with the
 * application context -- deliberately, because a session outlives the
 * activity it was born in (the tab strip keeps engines across recreation).
 * So the tap is bridged out of the engine (see the engine's
 * DateTimePickerScript), the ViewModel publishes a
 * [BrowserViewModel.DateTimePickRequest], and the UI -- which owns the one
 * activity the dialog can hang from -- shows the picker HERE.
 *
 * WHAT THE USER GETS is the platform's own dialog for the field's own type:
 * a calendar for `date` and `month`, a 24-hour clock for `time`, and both
 * in sequence for `datetime-local`. The field's `min`/`max` bound the
 * calendar the way the page asked. The answer is written back in the
 * field's own wire format, and the engine's page-side script is what fires
 * the `input` and `change` events a page's listeners are bound to.
 *
 * ONE AT A TIME. A second activation while a dialog is live dismisses the
 * first (the ViewModel already answered it with null); [show] also guards
 * by dismissing anything it still holds, so a stale dialog can never stack
 * under a fresh one.
 */
internal object DateTimePickDialogs {

    /** The one dialog this screen may have live, dismissed by the next show. */
    @Volatile
    private var active: DialogInterface? = null

    /**
     * Show the picker for [request] over [activity], answering exactly once
     * through [onDone]: the field's new value in its own format, or null
     * when the user dismissed the dialog.
     */
    fun show(
        activity: Activity,
        request: BrowserViewModel.DateTimePickRequest,
        onDone: (String?) -> Unit
    ) {
        active?.let { runCatching { it.dismiss() } }
        active = null
        when (request.type) {
            "time" -> showTime(activity, request, onDone)
            else -> showDate(activity, request, onDone)
        }
    }

    /**
     * The date stage. `date` and `month` answer here; `datetime-local`
     * chains into [showTime] carrying the picked day.
     */
    private fun showDate(
        activity: Activity,
        request: BrowserViewModel.DateTimePickRequest,
        onDone: (String?) -> Unit
    ) {
        val now = Calendar.getInstance()
        val (y, m, d) = parseDate(request.value, now)
        val dialog = DatePickerDialog(activity, { _, year, month, day ->
            if (request.type == "datetime-local") {
                showTime(activity, request, onDone, year, month, day)
            } else {
                onDone(formatDate(request.type, year, month, day))
            }
        }, y, m, d)
        bound(dialog.datePicker, request)
        answerOnce(dialog, onDone)
        dialog.show()
        active = dialog
    }

    private fun showTime(
        activity: Activity,
        request: BrowserViewModel.DateTimePickRequest,
        onDone: (String?) -> Unit,
        year: Int = 0,
        month: Int = 0,
        day: Int = 0
    ) {
        val now = Calendar.getInstance()
        val (h, min) = parseTime(request.value, now)
        val dialog = TimePickerDialog(activity, { _, hour, minute ->
            if (request.type == "datetime-local") {
                onDone("${formatDate("date", year, month, day)}T${formatTime(hour, minute)}")
            } else {
                onDone(formatTime(hour, minute))
            }
        }, h, min, true)
        answerOnce(dialog, onDone)
        dialog.show()
        active = dialog
    }

    /** Route the dialog's dismissal to the single answer. */
    private fun answerOnce(dialog: android.app.Dialog, onDone: (String?) -> Unit) {
        dialog.setOnCancelListener { onDone(null) }
        dialog.setOnDismissListener {
            if (active === dialog) active = null
        }
    }

    /**
     * Apply the field's `min`/`max` to the calendar, when they parse for its
     * type. A bound the other one makes impossible is left unset: the page's
     * combination, not the picker, is what has no answer.
     */
    private fun bound(picker: android.widget.DatePicker, request: BrowserViewModel.DateTimePickRequest) {
        val min = millisOrNull(request.min)
        val max = millisOrNull(request.max)
        if (min != null && (max == null || min <= max)) picker.minDate = min
        if (max != null && (min == null || min <= max)) picker.maxDate = max
    }

    // ---- pure value plumbing, pinned by DateTimePickFormatTest ----------

    /**
     * The field's current date part as (year, month0, day), today when the
     * field is empty and when its value does not parse -- a picker opening
     * on garbage would be a worse answer than one opening on today.
     */
    internal fun parseDate(value: String, today: Calendar): Triple<Int, Int, Int> {
        val m = Regex("^(\\d{4})-(\\d{2})(?:-(\\d{2}))?").find(value) ?: return Triple(
            today.get(Calendar.YEAR), today.get(Calendar.MONTH), today.get(Calendar.DAY_OF_MONTH)
        )
        val year = m.groupValues[1].toInt()
        val month = (m.groupValues[2].toInt() - 1).coerceIn(0, 11)
        val day = (m.groupValues[3].ifEmpty { "1" }.toInt()).coerceIn(1, 31)
        return Triple(year, month, day)
    }

    internal fun parseTime(value: String, now: Calendar): Pair<Int, Int> {
        val m = Regex("^(\\d{2}):(\\d{2})").find(value)
            ?: return Pair(now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE))
        return m.groupValues[1].toInt().coerceIn(0, 23) to m.groupValues[2].toInt().coerceIn(0, 59)
    }

    /** The wire format for the field's type: `date` or `month`.
     *
     * Locale.US is load-bearing: the field's wire format is ASCII digits,
     * and the default locale's `%d` is not (an Arabic device formats 2026
     * as ٢٠٢٦, which no date parser reads back).
     */
    internal fun formatDate(type: String, year: Int, month0: Int, day: Int): String =
        if (type == "month") "%04d-%02d".format(java.util.Locale.US, year, month0 + 1)
        else "%04d-%02d-%02d".format(java.util.Locale.US, year, month0 + 1, day)

    internal fun formatTime(hour: Int, minute: Int): String =
        "%02d:%02d".format(java.util.Locale.US, hour, minute)

    /**
     * A `min`/`max` attribute as epoch millis, null when it does not parse
     * -- `week`-style and partial values are not this dialog's to bound.
     */
    internal fun millisOrNull(bound: String): Long? {
        val m = Regex("^(\\d{4})-(\\d{2})(?:-(\\d{2}))?").find(bound) ?: return null
        val cal = Calendar.getInstance().apply {
            set(m.groupValues[1].toInt(), (m.groupValues[2].toInt() - 1).coerceIn(0, 11),
                m.groupValues[3].ifEmpty { "1" }.toInt(), 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }
}
