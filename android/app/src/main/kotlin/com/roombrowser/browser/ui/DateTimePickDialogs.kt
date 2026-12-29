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
 * a calendar for `date` and `month` (and for `week`, answered in the
 * field's own `YYYY-Www` wire form — no Android dialog speaks weeks
 * natively), a 24-hour clock for `time`, both in sequence for
 * `datetime-local`, an RGB picker for `color`, and a list for a `<select>`
 * dropdown — Chromium's select popup is a dialog with the same windowless
 * problem. The field's `min`/`max` bound the calendar the way the page
 * asked. The answer is written back in the field's own wire format, and
 * the engine's page-side script is what fires the `input` and `change`
 * events a page's listeners are bound to.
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
     * The join a `multiple` select's chosen values travel as: a multi-select
     * field's value is its options' selectedness, not a string, and the
     * U+0000 separator is what the engine's page-side script splits the
     * answer back on (no option value a page would realistically carry
     * contains a NUL — and one that did only mis-picks itself).
     */
    private const val SEP = "\u0000"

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
            "color" -> showColor(activity, request, onDone)
            else -> showDate(activity, request, onDone)
        }
    }

    /**
     * The date stage. `date`, `month` and `week` answer here (`week` after
     * the platform dialog hands back a day, translated to the field's own
     * `YYYY-Www` format — no Android dialog speaks it natively, so the
     * Monday rule and the week number are done here); `datetime-local`
     * chains into [showTime] carrying the picked day.
     */
    private fun showDate(
        activity: Activity,
        request: BrowserViewModel.DateTimePickRequest,
        onDone: (String?) -> Unit
    ) {
        val now = Calendar.getInstance()
        var (y, m, d) = parseDate(request.value, now)
        if (request.type == "week") {
            // A week's own wire form names no day; open the calendar on
            // that week's Monday when the field had a value, today when it
            // did not parse.
            weekMonday(request.value)?.let { monday ->
                y = monday.year
                m = monday.monthValue - 1
                d = monday.dayOfMonth
            }
        }
        val dialog = DatePickerDialog(activity, { _, year, month, day ->
            if (request.type == "datetime-local") {
                showTime(activity, request, onDone, year, month, day)
            } else if (request.type == "week") {
                onDone(weekFormat(year, month, day))
            } else {
                onDone(formatDate(request.type, year, month, day))
            }
        }, y, m, d)
        bound(dialog.datePicker, request)
        answerOnce(dialog, onDone)
        dialog.show()
        active = dialog
    }

    /**
     * The `color` stage: Android ships no color dialog, so this is the
     * platform's own widgets assembled into one — a live preview, one
     * slider per channel, the hex the field will carry, and OK/Cancel. The
     * answer is the six-digit lowercase hex an `<input type=color>` calls
     * its value; any dismissal answers null.
     *
     * Exactly-once is a local flag rather than [answerOnce]'s listeners:
     * OK answers and then dismisses, and the dismiss path must not answer
     * again over it.
     */
    private fun showColor(
        activity: Activity,
        request: BrowserViewModel.DateTimePickRequest,
        onDone: (String?) -> Unit
    ) {
        var (r, g, b) = parseColor(request.value)
        var answered = false
        fun answer(value: String?) {
            if (answered) return
            answered = true
            onDone(value)
        }
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val preview = android.view.View(activity)
        val hexLabel = android.widget.TextView(activity)
        fun paint() {
            preview.setBackgroundColor(android.graphics.Color.rgb(r, g, b))
            hexLabel.text = formatColor(r, g, b)
        }
        fun slider(initial: Int, set: (Int) -> Unit) = android.widget.SeekBar(activity).apply {
            max = 255
            progress = initial
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    bar: android.widget.SeekBar?,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    if (!fromUser) return
                    set(progress)
                    paint()
                }

                override fun onStartTrackingTouch(bar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar?) {}
            })
        }

        val root = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        // The Builder, not a bare Dialog: every picker dialog this object
        // shows that the e2e has proven on the CI emulator is an AlertDialog
        // (the select list is the proof), and one color run came back with
        // no OK on screen — the builder is the family the rest of this
        // screen already trusts.
        val dialog = android.app.AlertDialog.Builder(activity)
            .setTitle("Pick a color")
            .setView(root)
            .create()
        root.addView(
            preview,
            android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                dp(72)
            ).also { it.bottomMargin = dp(12) }
        )
        root.addView(hexLabel)
        root.addView(slider(r) { r = it })
        root.addView(slider(g) { g = it })
        root.addView(slider(b) { b = it })
        val buttons = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.END
        }
        buttons.addView(
            android.widget.Button(activity).apply {
                text = activity.getString(android.R.string.cancel)
                setOnClickListener {
                    answer(null)
                    dialog.dismiss()
                }
            }
        )
        buttons.addView(
            android.widget.Button(activity).apply {
                text = "OK"
                setOnClickListener {
                    answer(formatColor(r, g, b))
                    dialog.dismiss()
                }
            }
        )
        root.addView(buttons)
        paint()
        android.util.Log.d("RoomPickers", "color dialog up")
        dialog.setOnCancelListener { answer(null) }
        dialog.setOnDismissListener {
            if (active === dialog) active = null
            answer(null)
        }
        dialog.show()
        active = dialog
    }

    /**
     * The `<select>` stage. Chromium's select popup is a dialog with the
     * same window problem the date fields have, so the dropdown is served
     * here: a single tap on an item CHOOSES it — the platform pattern, one
     * tap and no OK step — while a `multiple` select gets checkboxes and
     * the OK/Cancel pair. Disabled options never made it into the request
     * (they are dropped at the parse, and the page-side deliver keeps
     * their selectedness as the page left it); a dismissal answers null,
     * so the field keeps the choice it had.
     *
     * Exactly-once is a local flag rather than [answerOnce]'s listeners:
     * an item tap answers and then dismisses, and the dismiss path must
     * not answer again over it.
     */
    internal fun showSelect(
        activity: Activity,
        request: BrowserViewModel.SelectPickRequest,
        onDone: (String?) -> Unit
    ) {
        active?.let { runCatching { it.dismiss() } }
        active = null
        var answered = false
        fun answer(value: String?) {
            if (answered) return
            answered = true
            onDone(value)
        }
        val labels = request.options.map { it.label.ifBlank { it.value } }.toTypedArray()
        val values = request.options.map { it.value }
        val builder = android.app.AlertDialog.Builder(activity)
        if (request.multiple) {
            val checked = request.options.map { it.selected }.toBooleanArray()
            builder.setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            builder.setPositiveButton(android.R.string.ok) { _, _ ->
                answer(values.filterIndexed { i, _ -> checked[i] }.joinToString(SEP))
            }
            builder.setNegativeButton(android.R.string.cancel) { _, _ -> answer(null) }
        } else {
            val selected = request.options.indexOfFirst { it.selected }
            builder.setSingleChoiceItems(labels, selected) { d, which ->
                answer(values[which])
                d.dismiss()
            }
            builder.setNegativeButton(android.R.string.cancel) { _, _ -> answer(null) }
        }
        val dialog = builder.create()
        dialog.setOnCancelListener { answer(null) }
        dialog.setOnDismissListener {
            if (active === dialog) active = null
            answer(null)
        }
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
        val min = boundMillis(request.min, request.type)
        val max = boundMillis(request.max, request.type)
        if (min != null && (max == null || min <= max)) picker.minDate = min
        if (max != null && (min == null || min <= max)) picker.maxDate = max
    }

    /** A `min`/`max` as epoch millis: ISO weeks go through their Monday,
     * everything else through the plain date prefix. */
    private fun boundMillis(bound: String, type: String): Long? {
        if (type == "week") {
            val monday = weekMonday(bound) ?: return null
            return Calendar.getInstance().apply {
                set(monday.year, monday.monthValue - 1, monday.dayOfMonth, 0, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }
        return millisOrNull(bound)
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

    /**
     * The time part as (hour, minute), now when the field is empty or its
     * value does not parse. A `datetime-local` field's value is the whole
     * `YYYY-MM-DDTHH:mm` — the `T` alternative is what reads the time out
     * of it, so its time dialog opens on the field's own value instead of
     * drifting to the wall clock.
     */
    internal fun parseTime(value: String, now: Calendar): Pair<Int, Int> {
        val m = Regex("(?:^|T)(\\d{2}):(\\d{2})").find(value)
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
     * -- partial values are not this dialog's to bound (week values are
     * routed through their Monday by [boundMillis]).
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

    /**
     * The Monday an ISO week `YYYY-Www` opens on, null when the value is not
     * one. Week 1 is the week holding January 4 -- the anchor the ISO rule
     * hangs on -- and `DAY_OF_WEEK = 1` is that week's Monday under ISO
     * numbering, so the calendar opens on the day the field names.
     */
    internal fun weekMonday(weekValue: String): java.time.LocalDate? {
        val m = Regex("^(\\d{4})-W(\\d{2})$").find(weekValue.trim()) ?: return null
        val year = m.groupValues[1].toInt()
        val week = m.groupValues[2].toInt()
        if (week !in 1..53) return null
        return java.time.LocalDate.of(year, 1, 4)
            .with(java.time.temporal.WeekFields.ISO.weekOfWeekBasedYear(), week.toLong())
            .with(java.time.temporal.ChronoField.DAY_OF_WEEK, 1L)
    }

    /** A picked calendar day as the field's `YYYY-Www` wire form. */
    internal fun weekFormat(year: Int, month0: Int, day: Int): String {
        val date = java.time.LocalDate.of(year, month0 + 1, day)
        val weeks = java.time.temporal.WeekFields.ISO
        return "%04d-W%02d".format(
            java.util.Locale.US, date.get(weeks.weekBasedYear()), date.get(weeks.weekOfWeekBasedYear())
        )
    }

    /**
     * An `<input type=color>` value as (r, g, b): `#rgb` or `#rrggbb`, black
     * when the field is empty or holds garbage -- black is what the platform
     * itself answers for an empty color field.
     */
    internal fun parseColor(value: String): Triple<Int, Int, Int> {
        val m = Regex("^#([0-9a-fA-F]{6}|[0-9a-fA-F]{3})$").find(value.trim())
            ?: return Triple(0, 0, 0)
        val hex = m.groupValues[1]
        return if (hex.length == 3) {
            Triple(hex[0].digitToInt(16) * 17, hex[1].digitToInt(16) * 17, hex[2].digitToInt(16) * 17)
        } else {
            Triple(
                hex.substring(0, 2).toInt(16),
                hex.substring(2, 4).toInt(16),
                hex.substring(4, 6).toInt(16)
            )
        }
    }

    /** The channels back as the field's `#rrggbb` value, lower-case as the
     * platform serialises it. */
    internal fun formatColor(r: Int, g: Int, b: Int): String =
        "#%02x%02x%02x".format(
            java.util.Locale.US, r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255)
        )
}
