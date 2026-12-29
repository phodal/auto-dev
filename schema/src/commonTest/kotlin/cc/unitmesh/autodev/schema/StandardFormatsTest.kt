package cc.unitmesh.autodev.schema

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StandardFormatsTest {
    private fun check(name: String, value: String, expected: Boolean) {
        assertEquals(expected, matchesStandardFormat(name, value), "$name <$value>")
    }

    @Test
    fun dateUsesRfc3339FullDateAndGregorianLeapDays() {
        check("date", "1963-06-19", true)
        check("date", "2020-02-29", true)
        check("date", "0400-02-29", true)
        check("date", "0001-01-01", true)
        check("date", "1582-10-10", true)
        check("date", "2021-02-29", false)
        check("date", "0100-02-29", false)
        check("date", "2100-02-29", false)
        check("date", "2020-02-30", false)
        check("date", "2020-04-31", false)
        check("date", "2020-01-32", false)
        check("date", "2024-00-15", false)
        check("date", "2024-01-00", false)
        check("date", "1998-1-20", false)
        check("date", "2013-350", false)
        check("date", "2020-11-28T23:55:45Z", false)
        check("date", " 2024-01-15", false)
        check("date", "2020-01-01\u0000", false)
        check("date", "1963-06-1\u09EA", false)
        check("date", "", false)
    }

    @Test
    fun dateTimeAndTimeRequireOffsetAndAllowLeapSecondsAtUtcMidnight() {
        check("date-time", "1963-06-19T08:30:06.283185Z", true)
        check("date-time", "1963-06-19t08:30:06.283185z", true)
        check("date-time", "1990-12-31T15:59:50.123-08:00", true)
        check("date-time", "1998-12-31T23:59:60Z", true)
        check("date-time", "1998-12-31T15:59:60.123-08:00", true)
        check("date-time", "1985-04-12T00:59:59.999999999999999Z", true)
        check("date-time", "1998-12-31T23:59:61Z", false)
        check("date-time", "1998-12-31T23:58:60Z", false)
        check("date-time", "1998-12-31T22:59:60Z", false)
        check("date-time", "1990-12-31T24:00:00Z", false)
        check("date-time", "1990-12-31T15:59:59-24:00", false)
        check("date-time", "1985-04-12T23:20:50+01", false)
        check("date-time", "1985-04-12T23:20Z", false)
        check("date-time", "1985-04-12T23:20:50.Z", false)
        check("date-time", "1985-04-12T23:20:50Z\n", false)
        check("date-time", "2013-350T01:01:01", false)
        check("time", "08:30:06Z", true)
        check("time", "08:30:06z", true)
        check("time", "12:34:56-00:00", true)
        check("time", "23:59:60Z", true)
        check("time", "01:29:60+01:30", true)
        check("time", "15:59:60-08:00", true)
        check("time", "00:29:60-23:30", true)
        check("time", "23:29:60+23:30", true)
        check("time", "23:59:60+01:00", false)
        check("time", "12:00:00", false)
        check("time", "08:30:06+0130", false)
        check("time", "08:30:06+01", false)
        check("time", "01:02:03Z+00:30", false)
        check("time", "08:30:06Z\n", false)
        check("time", "1\u09E8:00:00Z", false)
    }

    @Test
    fun durationFollowsRfc3339OrderWithoutFractionsOrWeekMix() {
        check("duration", "P4DT12H30M5S", true)
        check("duration", "P4Y", true)
        check("duration", "PT0S", true)
        check("duration", "P0D", true)
        check("duration", "P1M", true)
        check("duration", "PT1M", true)
        check("duration", "P2W", true)
        check("duration", "P1Y2M3DT4H5M6S", true)
        check("duration", "P01D", true)
        check("duration", "P1Y2M", true)
        check("duration", "PT1H2M", true)
        check("duration", "PT1M2S", true)
        check("duration", "P999999999999999999999999D", true)
        check("duration", "PT1D", false)
        check("duration", "P", false)
        check("duration", "P1YT", false)
        check("duration", "PT", false)
        check("duration", "P2D1Y", false)
        check("duration", "P1D2H", false)
        check("duration", "P1Y2W", false)
        check("duration", "P1Y2D", false)
        check("duration", "PT1H2S", false)
        check("duration", "PT0.5S", false)
        check("duration", "P1WT1H", false)
        check("duration", "P1D\n", false)
        check("duration", "P\u09E8Y", false)
        check("duration", "", false)
    }

    @Test
    fun uuidPointerAndRelativePointerMatchRfc4122AndRfc6901() {
        check("uuid", "2EB8AA08-AA98-11EA-B4AA-73B441D16380", true)
        check("uuid", "2eb8aa08-aa98-11ea-b4aa-73b441d16380", true)
        check("uuid", "00000000-0000-0000-0000-000000000000", true)
        check("uuid", "2eb8aa08-aa98-11ea-f4aa-73b441d16380", true)
        check("uuid", "2eb8aa08aa9811eab4aa73b441d16380", false)
        check("uuid", "urn:uuid:2eb8aa08-aa98-11ea-b4aa-73b441d16380", false)
        check("uuid", "{2eb8aa08-aa98-11ea-b4aa-73b441d16380}", false)
        check("uuid", "2eb8aa08-aa98-11ea-b4aa-73b441d16380\n", false)
        check("uuid", "\u09E8eb8aa08-aa98-11ea-b4aa-73b441d16380", false)
        check("json-pointer", "", true)
        check("json-pointer", "/", true)
        check("json-pointer", "/foo/bar~0/baz~1/%a", true)
        check("json-pointer", "/foo//bar", true)
        check("json-pointer", "/foo/bar/", true)
        check("json-pointer", "/foo/bar/\uD83D\uDE0E", true)
        check("json-pointer", "/foo\u0000bar\n\tbaz", true)
        check("json-pointer", "/foo/bar~", false)
        check("json-pointer", "/~2", false)
        check("json-pointer", "#", false)
        check("json-pointer", "a/a", false)
        check("json-pointer-uri-fragment", "#", true)
        check("json-pointer-uri-fragment", "#/", true)
        check("json-pointer-uri-fragment", "#/a/b~1c", true)
        check("json-pointer-uri-fragment", "#/a%2Fb", true)
        check("json-pointer-uri-fragment", "#/A", true)
        check("json-pointer-uri-fragment", "#/a b", false)
        check("json-pointer-uri-fragment", "/a", false)
        check("json-pointer-uri-fragment", "#/a%2", false)
        check("json-pointer-uri-fragment", "#/foo/bar/\uD83D\uDE0E", false)
        check("relative-json-pointer", "1", true)
        check("relative-json-pointer", "0/foo/bar", true)
        check("relative-json-pointer", "0#", true)
        check("relative-json-pointer", "120/foo/bar", true)
        check("relative-json-pointer", "100", true)
        check("relative-json-pointer", "0//", true)
        check("relative-json-pointer", "/foo/bar", false)
        check("relative-json-pointer", "01/a", false)
        check("relative-json-pointer", "0##", false)
        check("relative-json-pointer", "1#/foo/bar", false)
        check("relative-json-pointer", "1\n", false)
        check("relative-json-pointer", "", false)
    }

    @Test
    fun regexAcceptsPortablePatternsAndUnknownNamesStayFalse() {
        // Host engines differ from ECMA-262 unicode mode; JS injection belongs on the main line.
        assertTrue(matchesStandardFormat("regex", "([abc])+\\s+$"))
        assertTrue(matchesStandardFormat("regex", ""))
        assertTrue(matchesStandardFormat("regex", "a|b"))
        assertTrue(matchesStandardFormat("regex", "a{2,3}"))
        assertTrue(matchesStandardFormat("regex", "[^a-z]"))
        assertTrue(matchesStandardFormat("regex", "a+?"))
        assertFalse(matchesStandardFormat("regex", "^(abc]"))
        assertFalse(matchesStandardFormat("regex", "\\"))
        assertFalse(matchesStandardFormat("regex", "a)"))
        assertFalse(matchesStandardFormat("regex", "[abc"))
        assertFalse(matchesStandardFormat("email", "a@example.com"))
        assertFalse(matchesStandardFormat("unknown", "x"))
    }
}
