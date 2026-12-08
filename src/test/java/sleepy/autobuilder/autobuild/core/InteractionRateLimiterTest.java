package sleepy.autobuilder.autobuild.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InteractionRateLimiterTest {
    private static InteractionRateLimiter.Config config(int max, int margin, int window, int burst) {
        return new InteractionRateLimiter.Config(max, margin, window, burst);
    }

    @Test
    void hardCeilingIsNeverExceeded() {
        InteractionRateLimiter limiter = new InteractionRateLimiter();
        InteractionRateLimiter.Config config = config(30, 0, 1000, 30);
        for (int i = 0; i < 30; i++) {
            assertTrue(limiter.tryAcquire(0L, config), "attempt " + i);
        }
        assertFalse(limiter.tryAcquire(0L, config));
        assertEquals(30, limiter.usedLastSecond(0L));
        assertTrue(limiter.tryAcquire(1001L, config));
    }

    @Test
    void safetyMarginReducesTheEffectiveRate() {
        InteractionRateLimiter limiter = new InteractionRateLimiter();
        InteractionRateLimiter.Config config = config(30, 4, 1000, 30);
        for (int i = 0; i < 26; i++) {
            assertTrue(limiter.tryAcquire(0L, config), "attempt " + i);
        }
        assertFalse(limiter.tryAcquire(0L, config));
        assertEquals(26, config.effectiveLimit());
    }

    @Test
    void twoBTwoTSafeProfileStaysAtOrBelow25PerSecondWithBurstThree() {
        InteractionRateLimiter limiter = new InteractionRateLimiter();
        InteractionRateLimiter.Config config = config(30, 5, 1000, 3);
        for (int i = 0; i < 25; i++) {
            assertTrue(limiter.tryAcquire(i * 40L, config), "attempt " + i);
        }
        assertFalse(limiter.tryAcquire(960L, config));
        assertEquals(25, limiter.usedLastSecond(960L));
    }

    @Test
    void burstLimitPreventsSingleTickFloods() {
        InteractionRateLimiter limiter = new InteractionRateLimiter();
        InteractionRateLimiter.Config config = config(30, 0, 1000, 3);
        assertTrue(limiter.tryAcquire(0L, config));
        assertTrue(limiter.tryAcquire(0L, config));
        assertTrue(limiter.tryAcquire(0L, config));
        assertFalse(limiter.tryAcquire(0L, config));
        assertTrue(limiter.tryAcquire(101L, config));
    }

    @Test
    void configuredWindowIsEnforced() {
        InteractionRateLimiter limiter = new InteractionRateLimiter();
        InteractionRateLimiter.Config config = config(30, 4, 2000, 30);
        for (int i = 0; i < 26; i++) {
            assertTrue(limiter.tryAcquire(0L, config), "attempt " + i);
        }
        assertFalse(limiter.tryAcquire(1000L, config));
        assertTrue(limiter.tryAcquire(2001L, config));
    }

    @Test
    void remainingReflectsAllLimits() {
        InteractionRateLimiter limiter = new InteractionRateLimiter();
        InteractionRateLimiter.Config config = config(30, 4, 1000, 3);
        assertTrue(limiter.tryAcquire(0L, config));
        assertTrue(limiter.tryAcquire(0L, config));
        assertEquals(1, limiter.remaining(0L, config));
        assertTrue(limiter.tryAcquire(0L, config));
        assertEquals(0, limiter.remaining(0L, config));
    }
}
