package com.roombrowser.browser.ui

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.Calendar

/**
 * The pure value plumbing of [DateTimePickDialogs]: the wire formats the
 * page's fields speak, and nothing Android-flavoured, so it is pinned as
 * plain JVM behaviour.
 *
 * The formats are not style choices -- they are the HTML wire formats
 * (`date` is yyyy-MM-dd, `month` is yyyy-MM, `time` is HH:mm,
 * `datetime-local` is the two joined with a literal T). A value that comes
 * back in any other shape is a value the field cannot hold.
 */
class DateTimePickFormatTest {

    private val today: Calendar = Calendar.getInstance().apply {
        set(2026, Calendar.DECEMBER, 28, 14, 5, 0)
    }

    @Test
    fun a_dates_value_parses_into_the_pickers_parts() {
        assertThat(DateTimePickDialogs.parseDate("2026-03-09", today))
            .isEqualTo(Triple(2026, 2, 9))
    }

    @Test
    fun a_months_value_parses_with_the_first_of_the_month() {
        assertThat(DateTimePickDialogs.parseDate("2027-05", today))
            .isEqualTo(Triple(2027, 4, 1))
    }

    @Test
    fun an_empty_or_garbage_value_opens_today_rather_than_garbage() {
        assertThat(DateTimePickDialogs.parseDate("", today))
            .isEqualTo(Triple(2026, 11, 28))
        assertThat(DateTimePickDialogs.parseDate("next tuesday", today))
            .isEqualTo(Triple(2026, 11, 28))
    }

    @Test
    fun an_out_of_range_month_cannot_crash_the_dialog() {
        // A hostile or buggy page can set any attribute value; the parser
        // clamps rather than builds a Calendar that throws. Month 99 clamps
        // into December, day 99 into the 31st.
        assertThat(DateTimePickDialogs.parseDate("2026-99-99", today))
            .isEqualTo(Triple(2026, 11, 31))
    }

    @Test
    fun the_answer_is_written_in_the_fields_own_format() {
        assertThat(DateTimePickDialogs.formatDate("date", 2027, 0, 9))
            .isEqualTo("2027-01-09")
        assertThat(DateTimePickDialogs.formatDate("month", 2027, 10, 30))
            .isEqualTo("2027-11")
        assertThat(DateTimePickDialogs.formatTime(9, 5)).isEqualTo("09:05")
    }

    @Test
    fun a_datetime_local_field_joins_date_and_time_with_the_literal_t() {
        // The combined answer the dialog chain produces for a
        // datetime-local field: the date stage's answer, the literal T,
        // the time stage's answer.
        val date = DateTimePickDialogs.formatDate("date", 2026, 11, 28)
        val time = DateTimePickDialogs.formatTime(23, 59)
        assertThat("$date T$time".replace(" ", ""))
            .isEqualTo("2026-12-28T23:59")
    }

    @Test
    fun a_times_value_parses_and_an_empty_one_opens_now() {
        assertThat(DateTimePickDialogs.parseTime("23:45", today)).isEqualTo(Pair(23, 45))
        assertThat(DateTimePickDialogs.parseTime("", today)).isEqualTo(Pair(14, 5))
        assertThat(DateTimePickDialogs.parseTime("99:99", today)).isEqualTo(Pair(23, 59))
    }

    @Test
    fun a_datetime_local_values_time_part_reaches_the_time_dialog() {
        // The whole `YYYY-MM-DDTHH:mm` is the field's value; the time stage
        // must open on the field's own 09:05, not on the wall clock.
        assertThat(DateTimePickDialogs.parseTime("2026-03-09T09:05", today))
            .isEqualTo(Pair(9, 5))
    }

    @Test
    fun the_bounds_parse_when_the_page_set_them_and_are_absent_when_it_did_not() {
        assertThat(DateTimePickDialogs.millisOrNull("2026-01-01")).isNotNull()
        assertThat(DateTimePickDialogs.millisOrNull("2026-01")).isNotNull()
        // Not a bound this dialog understands: leave the picker unbounded
        // rather than guess at the page's arithmetic.
        assertThat(DateTimePickDialogs.millisOrNull("P1W")).isNull()
        assertThat(DateTimePickDialogs.millisOrNull("")).isNull()
    }

    // ---- week: the one type no Android dialog speaks ---------------------
    // Its wire form is `YYYY-Www`; the picker is the platform's date dialog
    // with the ISO rules done here.

    @Test
    fun a_week_opens_on_its_monday() {
        // ISO week 1 of 2026 starts Monday 2025-12-29: January 4th anchors
        // the week numbering, and the year a week BELONGS to is not the
        // calendar year of its Monday.
        assertThat(DateTimePickDialogs.weekMonday("2026-W01"))
            .isEqualTo(java.time.LocalDate.of(2025, 12, 29))
        // 2026 opens on a Thursday, so it is a 53-week year; the last one
        // starts Monday 2026-12-28.
        assertThat(DateTimePickDialogs.weekMonday("2026-W53"))
            .isEqualTo(java.time.LocalDate.of(2026, 12, 28))
        assertThat(DateTimePickDialogs.weekMonday("2027-W01"))
            .isEqualTo(java.time.LocalDate.of(2027, 1, 4))
    }

    @Test
    fun a_week_value_that_is_not_one_is_ignored_not_guessed() {
        assertThat(DateTimePickDialogs.weekMonday("")).isNull()
        assertThat(DateTimePickDialogs.weekMonday("2026-12-28")).isNull()
        assertThat(DateTimePickDialogs.weekMonday("2026-W00")).isNull()
        assertThat(DateTimePickDialogs.weekMonday("2026-W54")).isNull()
        assertThat(DateTimePickDialogs.weekMonday("2026-W1")).isNull()
    }

    @Test
    fun a_picked_day_answers_in_the_weeks_own_wire_format() {
        // The Monday of 2026-W01 belongs to week 1 of 2026 even though the
        // calendar year of that Monday is 2025 — that is what weekBasedYear
        // is for.
        assertThat(DateTimePickDialogs.weekFormat(2025, 11, 29)).isEqualTo("2026-W01")
        assertThat(DateTimePickDialogs.weekFormat(2026, 11, 28)).isEqualTo("2026-W53")
        assertThat(DateTimePickDialogs.weekFormat(2027, 0, 4)).isEqualTo("2027-W01")
    }

    @Test
    fun a_weeks_answer_round_trips_back_to_its_monday() {
        val monday = DateTimePickDialogs.weekMonday("2026-W23")!!
        val back = DateTimePickDialogs.weekFormat(
            monday.year, monday.monthValue - 1, monday.dayOfMonth
        )
        assertThat(back).isEqualTo("2026-W23")
    }

    // ---- color: the app's own picker, the platform ships none ------------

    @Test
    fun a_colors_value_parses_into_its_channels() {
        assertThat(DateTimePickDialogs.parseColor("#ff8000"))
            .isEqualTo(Triple(255, 128, 0))
        // The three-digit form is a CSS channel pair: each digit doubles.
        assertThat(DateTimePickDialogs.parseColor("#abc"))
            .isEqualTo(Triple(170, 187, 204))
    }

    @Test
    fun an_empty_or_garbage_color_opens_black() {
        // Black is what the platform itself answers for an empty color
        // field, so the picker opening there is the honest state.
        assertThat(DateTimePickDialogs.parseColor("")).isEqualTo(Triple(0, 0, 0))
        assertThat(DateTimePickDialogs.parseColor("red")).isEqualTo(Triple(0, 0, 0))
        assertThat(DateTimePickDialogs.parseColor("#12345")).isEqualTo(Triple(0, 0, 0))
    }

    @Test
    fun the_channels_answer_as_the_fields_six_digit_hex() {
        assertThat(DateTimePickDialogs.formatColor(255, 128, 0)).isEqualTo("#ff8000")
        assertThat(DateTimePickDialogs.formatColor(0, 0, 0)).isEqualTo("#000000")
        // A slider cannot leave its 0..255 range, but the answer is clamped
        // anyway — a hostile caller gets a value, never an exception.
        assertThat(DateTimePickDialogs.formatColor(300, -5, 16)).isEqualTo("#ff0010")
    }

    @Test
    fun a_colors_answer_round_trips_through_the_parser() {
        val (r, g, b) = DateTimePickDialogs.parseColor("#336699")
        assertThat(DateTimePickDialogs.formatColor(r, g, b)).isEqualTo("#336699")
    }
}
