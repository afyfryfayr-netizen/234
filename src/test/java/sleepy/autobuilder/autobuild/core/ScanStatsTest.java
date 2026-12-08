package sleepy.autobuilder.autobuild.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScanStatsTest {
    @Test
    void completeRequiresEveryPositionToBeRead() {
        ScanStats stats = new ScanStats();
        stats.start(3, 2, 1000L);
        stats.markRead();
        stats.air();
        stats.markRead();
        stats.nonAir();
        stats.markCorrect();

        assertFalse(stats.complete());
        assertFalse(stats.plausible());

        stats.markRead();
        stats.nonAir();
        stats.markPending();
        stats.finish(1500L);

        assertTrue(stats.complete());
        assertTrue(stats.plausible());
        assertEquals(3, stats.read());
        assertEquals(1, stats.expectedAir());
        assertEquals(2, stats.expectedNonAir());
        assertEquals(500L, stats.durationMs(9999L));
    }

    @Test
    void unavailableIsNeverCountedAsAir() {
        ScanStats stats = new ScanStats();
        stats.start(2, 1, 0L);
        stats.markRead();
        stats.nonAir();
        stats.markCorrect();
        stats.markUnavailable();

        assertFalse(stats.complete());
        assertFalse(stats.plausible());
        assertEquals(1, stats.read());
        assertEquals(1, stats.unavailable());
        assertEquals(0, stats.expectedAir());
    }

    @Test
    void allAirScanIsRejected() {
        ScanStats stats = new ScanStats();
        stats.start(2, 100, 0L);
        stats.markRead();
        stats.air();
        stats.markRead();
        stats.air();

        assertTrue(stats.complete());
        assertTrue(stats.allAir());
        assertFalse(stats.plausible());
    }

    @Test
    void retryReadReplacesUnavailableWithoutDoubleCounting() {
        ScanStats stats = new ScanStats();
        stats.start(1, 1, 0L);
        stats.markUnavailable();
        stats.beginPass(2);
        stats.markRetryRead();
        stats.nonAir();
        stats.markPending();

        assertEquals(1, stats.attempted());
        assertEquals(1, stats.read());
        assertEquals(0, stats.unavailable());
        assertEquals(2, stats.pass());
        assertTrue(stats.complete());
        assertTrue(stats.plausible());
    }

    @Test
    void errorsBlockCompletion() {
        ScanStats stats = new ScanStats();
        stats.start(1, 1, 0L);
        stats.markError();

        assertFalse(stats.complete());
        assertFalse(stats.plausible());
        assertEquals(1, stats.errors());
    }

    @Test
    void summaryReportsAllRequiredCategories() {
        ScanStats stats = new ScanStats();
        stats.start(10, 4, 0L);
        stats.markRead();
        stats.air();
        stats.markRead();
        stats.nonAir();
        stats.markCorrect();
        stats.markRead();
        stats.nonAir();
        stats.markWrongType();
        stats.markPending();
        stats.markRead();
        stats.nonAir();
        stats.markWrongState();
        stats.markIgnored();
        stats.markExtra();
        stats.markProtected();
        stats.finish(250L);

        String summary = stats.summary(250L);
        assertTrue(summary.contains("total=10"));
        assertTrue(summary.contains("read=4"));
        assertTrue(summary.contains("air=1"));
        assertTrue(summary.contains("non-air=3"));
        assertTrue(summary.contains("wrong-type=1"));
        assertTrue(summary.contains("wrong-state=1"));
        assertTrue(summary.contains("protected=1"));
        assertTrue(summary.contains("extra=1"));
        assertTrue(summary.contains("duration=250ms"));
    }
}
