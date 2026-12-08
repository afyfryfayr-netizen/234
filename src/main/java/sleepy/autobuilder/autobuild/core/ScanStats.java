package sleepy.autobuilder.autobuild.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure counters for one schematic scan. A position is only counted as read after Litematica
 * actually returned an expected state for it. Unavailable positions are never folded into air.
 *
 * <p>The engine uses {@link #complete()} and {@link #allAir()} to refuse a false "build complete"
 * when the schematic world was not ready, a chunk was missing, or the selected placement does not
 * correspond to the schematic that was scanned.</p>
 */
public final class ScanStats {
    private long total;
    private long attempted;
    private long read;
    private long expectedAir;
    private long expectedNonAir;
    private long correct;
    private long wrongType;
    private long wrongState;
    private long pending;
    private long ignored;
    private long protectedPositions;
    private long extra;
    private long unavailable;
    private long errors;
    private int pass = 1;
    private int declaredBlocks;
    private long startedMs;
    private long finishedMs;

    public void start(long totalPositions, int declaredBlockCount, long nowMs) {
        total = Math.max(0L, totalPositions);
        declaredBlocks = Math.max(0, declaredBlockCount);
        startedMs = nowMs;
        finishedMs = 0L;
        attempted = 0L;
        read = 0L;
        expectedAir = 0L;
        expectedNonAir = 0L;
        correct = 0L;
        wrongType = 0L;
        wrongState = 0L;
        pending = 0L;
        ignored = 0L;
        protectedPositions = 0L;
        extra = 0L;
        unavailable = 0L;
        errors = 0L;
        pass = 1;
    }

    public void finish(long nowMs) {
        finishedMs = nowMs;
    }

    /** A normal first-pass read. */
    public void markRead() {
        attempted++;
        read++;
    }

    /** A successful retry of a position that was unavailable in an earlier pass. */
    public void markRetryRead() {
        if (unavailable > 0) unavailable--;
        read++;
    }

    public void air() {
        expectedAir++;
    }

    public void nonAir() {
        expectedNonAir++;
    }

    public void markCorrect() {
        correct++;
    }

    public void markWrongType() {
        wrongType++;
    }

    public void markWrongState() {
        wrongState++;
    }

    public void markPending() {
        pending++;
    }

    public void markIgnored() {
        ignored++;
    }

    public void markProtected() {
        protectedPositions++;
    }

    public void markExtra() {
        extra++;
    }

    public void markUnavailable() {
        attempted++;
        unavailable++;
    }

    public void markError() {
        attempted++;
        errors++;
    }

    public void beginPass(int nextPass) {
        pass = Math.max(1, nextPass);
    }

    public long total() {
        return total;
    }

    public long attempted() {
        return attempted;
    }

    public long read() {
        return read;
    }

    public long expectedAir() {
        return expectedAir;
    }

    public long expectedNonAir() {
        return expectedNonAir;
    }

    public long correct() {
        return correct;
    }

    public long wrongType() {
        return wrongType;
    }

    public long wrongState() {
        return wrongState;
    }

    public long pending() {
        return pending;
    }

    public long ignored() {
        return ignored;
    }

    public long protectedPositions() {
        return protectedPositions;
    }

    public long extra() {
        return extra;
    }

    public long unavailable() {
        return unavailable;
    }

    public long errors() {
        return errors;
    }

    public int pass() {
        return pass;
    }

    public int declaredBlocks() {
        return declaredBlocks;
    }

    public long durationMs(long nowMs) {
        long end = finishedMs > 0L ? finishedMs : nowMs;
        return Math.max(0L, end - startedMs);
    }

    /** True only when every position in the region was read and no problem was recorded. */
    public boolean complete() {
        return total > 0L && read == total && unavailable == 0L && errors == 0L;
    }

    /** A region whose every readable position is air cannot be a successful non-empty build. */
    public boolean allAir() {
        return read > 0L && expectedNonAir == 0L;
    }

    /**
     * A scan is usable for building only when it is complete and contains at least one non-air
     * expected block. The declared-block count is reported for diagnosis; it is not trusted as a
     * substitute for actually reading the schematic world.
     */
    public boolean plausible() {
        return complete() && !allAir();
    }

    public List<String> summaryLines(long nowMs) {
        List<String> lines = new ArrayList<>(3);
        lines.add(String.format(Locale.ROOT,
                "Scan totals: total=%d, attempted=%d, read=%d, air=%d, non-air=%d, declared=%d, pass=%d, duration=%dms",
                total, attempted, read, expectedAir, expectedNonAir, declaredBlocks, pass,
                durationMs(nowMs)));
        lines.add(String.format(Locale.ROOT,
                "Scan results: correct=%d, wrong-type=%d, wrong-state=%d, pending=%d, ignored=%d, protected=%d, extra=%d",
                correct, wrongType, wrongState, pending, ignored, protectedPositions, extra));
        lines.add(String.format(Locale.ROOT,
                "Scan problems: unavailable=%d, errors=%d, complete=%s, all-air=%s",
                unavailable, errors, complete(), allAir()));
        return lines;
    }

    public String summary(long nowMs) {
        return String.join(" | ", summaryLines(nowMs));
    }
}
