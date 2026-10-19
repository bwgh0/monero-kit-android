package io.horizontalsystems.monerokit.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The height for a date must not depend on the device locale. Locales with a
 * non-Gregorian calendar (th-TH, ja-JP-u-ca-japanese) or non-Latin digits
 * (fa, ar, my, bn, ne) used to miss every table key and throw
 * "endless loop looking for blockheight", or give height 0.
 */
class RestoreHeightLocaleTest {

    private val savedLocale = Locale.getDefault()
    private val savedZone = TimeZone.getDefault()

    @After
    fun restore() {
        Locale.setDefault(savedLocale)
        TimeZone.setDefault(savedZone)
    }

    private val locales = listOf(
        "en-US", "th-TH", "fa-IR", "ar-EG", "ar-SA", "my-MM", "bn-BD", "ne-NP",
        "hi-IN", "ja-JP-u-ca-japanese", "he-IL", "th-TH-u-nu-thai", "ar-SA-u-ca-islamic",
        "fa-IR-u-ca-persian", "mr-IN", "ps-AF", "zh-CN", "ru-RU", "de-DE", "tr-TR"
    ).map(Locale::forLanguageTag)

    private val zones = listOf("UTC", "Asia/Tehran", "America/Los_Angeles", "Pacific/Kiritimati")

    private fun utc(date: String): Date = Date(java.time.LocalDate.parse(date)
        .atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli())

    /** Old, recent, table-end, today and future dates, plus odd times of day. */
    private val dates: List<Date> = listOf(
        "2014-04-18", "2014-05-02", "2014-05-10", "2015-03-15", "2016-02-29", "2018-07-04",
        "2020-12-31", "2023-01-01", "2025-06-15", "2026-01-20", "2026-02-01", "2026-02-15",
        "2026-03-01", "2026-10-19", "2027-06-01", "2030-01-01"
    ).map(::utc) + listOf(
        Date(), // today
        Date(utc("2026-10-19").time + 23 * 3_600_000L + 59 * 60_000L), // late in the UTC day
        Date(utc("2025-11-30").time + 12 * 3_600_000L)
    )

    /** Heights from the original code under en-US (2026-10-19 baseline). */
    private val golden = mapOf(
        "2014-04-18" to 0L,
        "2014-05-02" to 0L,
        "2014-05-10" to 29_358L,
        "2015-03-15" to 473_839L,
        "2016-02-29" to 973_454L,
        "2018-07-04" to 1_607_434L,
        "2020-12-31" to 2_262_422L,
        "2023-01-01" to 2_788_322L,
        "2025-06-15" to 3_432_632L,
        "2026-01-20" to 3_590_134L,
        "2026-02-01" to 3_598_762L,
        "2026-02-15" to 3_608_840L,
        "2026-03-01" to 3_618_920L,
        "2026-10-19" to 3_785_960L,
        "2027-06-01" to 3_947_960L,
        "2030-01-01" to 4_628_360L
    )

    private fun heightsIn(locale: Locale, zone: String): List<Long> {
        Locale.setDefault(locale)
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        return dates.map { RestoreHeight.getInstance().getHeight(it) }
    }

    @Test
    fun goldenHeightsUnderEnUs() {
        Locale.setDefault(Locale.US)
        for ((day, expected) in golden) {
            assertEquals(day, expected, RestoreHeight.getInstance().getHeight(utc(day)))
        }
    }

    @Test
    fun everyLocaleGivesTheEnUsHeight() {
        val expected = heightsIn(Locale.US, "UTC")
        val failures = mutableListOf<String>()
        for (locale in locales) for (zone in zones) {
            val got = try {
                heightsIn(locale, zone)
            } catch (e: Exception) {
                failures += "${locale.toLanguageTag()} $zone: ${e.javaClass.simpleName} ${e.message}"
                continue
            }
            if (got != expected) failures += "${locale.toLanguageTag()} $zone: $got != $expected"
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun dateStringParsesTheSameInEveryLocale() {
        Locale.setDefault(Locale.US)
        val expected = RestoreHeight.getInstance().getHeight("2025-06-15")
        val failures = mutableListOf<String>()
        for (locale in locales) {
            Locale.setDefault(locale)
            val got = runCatching { RestoreHeight.getInstance().getHeight("2025-06-15") }
            if (got.getOrNull() != expected) failures += "${locale.toLanguageTag()}: $got"
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test
    fun newWalletHeightIsNeverZero() {
        for (locale in locales) {
            Locale.setDefault(locale)
            val height = RestoreHeight.getInstance().getHeightForNewWallet(Date())
            assertTrue("${locale.toLanguageTag()}: $height", height >= 3_600_200L)
            // A clock before 2014 still gets a usable start, not block 0.
            val badClock = RestoreHeight.getInstance().getHeightForNewWallet(utc("2001-01-01"))
            assertTrue("${locale.toLanguageTag()}: $badClock", badClock >= 3_600_200L)
        }
    }

    @Test
    fun restoreHeightNeverPassesTheDate() {
        // Each first-of-month table height is the height at that date: a restore
        // height for a date must not be above the height of the next table date.
        Locale.setDefault(Locale.US)
        val rh = RestoreHeight.getInstance()
        assertTrue(rh.getHeight(utc("2025-06-30")) <= rh.getHeight(utc("2025-07-03")))
        assertTrue(rh.getHeight(utc("2025-07-01")) <= 3_445_580L)
    }
}
