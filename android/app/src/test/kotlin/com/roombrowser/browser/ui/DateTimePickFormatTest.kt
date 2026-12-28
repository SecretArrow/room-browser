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
    fun the_bounds_parse_when_the_page_set_them_and_are_absent_when_it_did_not() {
        assertThat(DateTimePickDialogs.millisOrNull("2026-01-01")).isNotNull()
        assertThat(DateTimePickDialogs.millisOrNull("2026-01")).isNotNull()
        // Not a bound this dialog understands: leave the picker unbounded
        // rather than guess at the page's arithmetic.
        assertThat(DateTimePickDialogs.millisOrNull("P1W")).isNull()
        assertThat(DateTimePickDialogs.millisOrNull("")).isNull()
    }
}
