package com.tap.scheduling;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NextRunCalculatorTest {

    @Test
    void cronIsEvaluatedInTheScheduleTimeZone() {
        var spec = new NextRunCalculator.Spec("CRON", "0 0 9 * * *", null, null, "Asia/Kolkata");
        // 2027-01-10 05:00 UTC = 10:30 IST, so the next 09:00 IST is the following day at 03:30 UTC.
        var next = NextRunCalculator.next(spec, Instant.parse("2027-01-10T05:00:00Z"), null, false).orElseThrow();
        assertEquals(OffsetDateTime.parse("2027-01-11T03:30:00Z"), next);
    }

    @Test
    void cronKeepsLocalTimeAcrossDaylightSaving() {
        var spec = new NextRunCalculator.Spec("CRON", "0 0 9 * * *", null, null, "America/New_York");
        var before = NextRunCalculator.next(spec, Instant.parse("2027-03-12T15:00:00Z"), null, false).orElseThrow();
        var after = NextRunCalculator.next(spec, before.toInstant(), null, false).orElseThrow();
        assertEquals(14, before.withOffsetSameInstant(ZoneOffset.UTC).getHour());  // EST, UTC-5
        assertEquals(13, after.withOffsetSameInstant(ZoneOffset.UTC).getHour());   // EDT, UTC-4
    }

    @Test
    void intervalSkipsMissedSlotsAndStaysOnTheGrid() {
        var spec = new NextRunCalculator.Spec("INTERVAL", null, 3600, null, "UTC");
        var last = OffsetDateTime.parse("2027-01-01T00:00:00Z");
        var next = NextRunCalculator.next(spec, Instant.parse("2027-01-01T05:30:00Z"), last, true).orElseThrow();
        assertEquals(OffsetDateTime.parse("2027-01-01T06:00:00Z"), next);
    }

    @Test
    void onceRunsOnlyOnce() {
        var runAt = OffsetDateTime.parse("2027-02-01T09:00:00+05:30");
        var spec = new NextRunCalculator.Spec("ONCE", null, null, runAt, "Asia/Kolkata");
        assertEquals(runAt.withOffsetSameInstant(ZoneOffset.UTC),
                NextRunCalculator.next(spec, Instant.parse("2027-01-01T00:00:00Z"), null, false).orElseThrow());
        assertTrue(NextRunCalculator.next(spec, Instant.parse("2027-03-01T00:00:00Z"), null, true).isEmpty());
    }
}
