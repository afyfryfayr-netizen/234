package sleepy.autobuilder.autobuild.core;

/**
 * Coherent printing-speed presets. A preset only supplies starting values; every value remains an
 * individual setting so advanced users can tune one dimension without losing the rest.
 *
 * <p>Every preset is constrained by {@link InteractionRateLimiter#HARD_MAX_PER_SECOND}: no preset
 * can send more than 30 block-placement interactions in any rolling second. The effective rate is
 * {@code maxInteractionsPerSecond - safetyMargin}.</p>
 */
public enum SpeedPreset {
    SAFE("Safe", 1, 10, 6, 4, 2, 16, 4, 1000, 2, 100),
    NORMAL("Normal", 2, 5, 3, 16, 0, 30, 4, 1000, 3, 40),
    FAST("Fast", 4, 3, 2, 32, 0, 30, 2, 1000, 4, 20),
    TWO_B_TWO_SAFE("2b2t Safe", 1, 6, 6, 8, 1, 30, 5, 1000, 3, 60),
    CUSTOM("Custom", 2, 5, 3, 16, 0, 30, 4, 1000, 3, 40);

    private final String title;
    private final int actionsPerTick;
    private final int verifyDelayTicks;
    private final int retryDelayTicks;
    private final int maxPendingVerifications;
    private final int placementDelayTicks;
    private final int maxInteractionsPerSecond;
    private final int safetyMargin;
    private final int rateWindowMs;
    private final int burstSize;
    private final int positionCooldownMs;

    SpeedPreset(String title, int actionsPerTick, int verifyDelayTicks, int retryDelayTicks,
                int maxPendingVerifications, int placementDelayTicks, int maxInteractionsPerSecond,
                int safetyMargin, int rateWindowMs, int burstSize, int positionCooldownMs) {
        this.title = title;
        this.actionsPerTick = actionsPerTick;
        this.verifyDelayTicks = verifyDelayTicks;
        this.retryDelayTicks = retryDelayTicks;
        this.maxPendingVerifications = maxPendingVerifications;
        this.placementDelayTicks = placementDelayTicks;
        this.maxInteractionsPerSecond = Math.max(1, Math.min(InteractionRateLimiter.HARD_MAX_PER_SECOND,
                maxInteractionsPerSecond));
        this.safetyMargin = Math.max(0, Math.min(InteractionRateLimiter.HARD_MAX_PER_SECOND - 1, safetyMargin));
        this.rateWindowMs = Math.max(250, Math.min(2000, rateWindowMs));
        this.burstSize = Math.max(1, Math.min(InteractionRateLimiter.HARD_MAX_PER_SECOND, burstSize));
        this.positionCooldownMs = Math.max(0, Math.min(1000, positionCooldownMs));
    }

    public String title() {
        return title;
    }

    public int actionsPerTick() {
        return actionsPerTick;
    }

    public int verifyDelayTicks() {
        return verifyDelayTicks;
    }

    public int retryDelayTicks() {
        return retryDelayTicks;
    }

    public int maxPendingVerifications() {
        return maxPendingVerifications;
    }

    public int placementDelayTicks() {
        return placementDelayTicks;
    }

    public int maxInteractionsPerSecond() {
        return maxInteractionsPerSecond;
    }

    public int safetyMargin() {
        return safetyMargin;
    }

    public int rateWindowMs() {
        return rateWindowMs;
    }

    public int burstSize() {
        return burstSize;
    }

    public int positionCooldownMs() {
        return positionCooldownMs;
    }

    public int effectiveInteractionsPerSecond() {
        return Math.max(1, Math.min(InteractionRateLimiter.HARD_MAX_PER_SECOND,
                maxInteractionsPerSecond - safetyMargin));
    }

    @Override
    public String toString() {
        return title;
    }
}
