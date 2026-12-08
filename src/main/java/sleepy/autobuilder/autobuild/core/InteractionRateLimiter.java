package sleepy.autobuilder.autobuild.core;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Shared rolling-window limiter for block-placement interactions.
 *
 * <p>Three independent limits are enforced at once:</p>
 * <ul>
 *   <li>a hard ceiling of 30 interactions in any rolling 1000 ms,</li>
 *   <li>the configured rate (maximum minus safety margin) in the configured window, and</li>
 *   <li>a short burst ceiling over 100 ms.</li>
 * </ul>
 *
 * <p>The limiter counts attempts that are about to be sent, including attempts that the server may
 * reject. It never lets a configured profile exceed the 30/s hard ceiling.</p>
 */
public final class InteractionRateLimiter {
    public static final int HARD_MAX_PER_SECOND = 30;
    public static final int HARD_WINDOW_MS = 1000;
    public static final int BURST_WINDOW_MS = 100;

    public record Config(int maxPerSecond, int safetyMargin, int windowMs, int burstSize) {
        public Config {
            maxPerSecond = Math.max(1, Math.min(HARD_MAX_PER_SECOND, maxPerSecond));
            safetyMargin = Math.max(0, Math.min(HARD_MAX_PER_SECOND - 1, safetyMargin));
            windowMs = Math.max(250, Math.min(2000, windowMs));
            burstSize = Math.max(1, Math.min(HARD_MAX_PER_SECOND, burstSize));
        }

        public int effectiveLimit() {
            return Math.max(1, Math.min(HARD_MAX_PER_SECOND, maxPerSecond - safetyMargin));
        }
    }

    private final Deque<Long> attempts = new ArrayDeque<>();
    private long lastNow = Long.MIN_VALUE;

    public synchronized boolean tryAcquire(long nowMs, Config config) {
        if (config == null) return false;
        long now = Math.max(nowMs, lastNow);
        lastNow = now;
        prune(now);
        if (count(now, HARD_WINDOW_MS) >= HARD_MAX_PER_SECOND) return false;
        if (count(now, config.windowMs()) >= config.effectiveLimit()) return false;
        if (count(now, BURST_WINDOW_MS) >= config.burstSize()) return false;
        attempts.addLast(now);
        return true;
    }

    public synchronized int usedInWindow(long nowMs, int windowMs) {
        long now = Math.max(nowMs, lastNow);
        prune(now);
        return count(now, Math.max(1, windowMs));
    }

    public synchronized int usedLastSecond(long nowMs) {
        return usedInWindow(nowMs, HARD_WINDOW_MS);
    }

    public synchronized int remaining(long nowMs, Config config) {
        if (config == null) return 0;
        long now = Math.max(nowMs, lastNow);
        prune(now);
        int hard = HARD_MAX_PER_SECOND - count(now, HARD_WINDOW_MS);
        int configured = config.effectiveLimit() - count(now, config.windowMs());
        int burst = config.burstSize() - count(now, BURST_WINDOW_MS);
        return Math.max(0, Math.min(hard, Math.min(configured, burst)));
    }

    public synchronized void clear() {
        attempts.clear();
        lastNow = Long.MIN_VALUE;
    }

    private void prune(long now) {
        long cutoff = now - 2000L;
        while (!attempts.isEmpty() && attempts.peekFirst() <= cutoff) {
            attempts.removeFirst();
        }
    }

    private int count(long now, int windowMs) {
        long cutoff = now - Math.max(1, windowMs);
        int count = 0;
        for (Long attempt : attempts) {
            if (attempt > cutoff) count++;
        }
        return count;
    }
}
