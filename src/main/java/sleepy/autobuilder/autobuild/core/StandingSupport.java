package sleepy.autobuilder.autobuild.core;

/**
 * Shared rule for deciding whether the collision top of the block below a candidate feet cell is
 * a usable standing surface.
 *
 * <p>A normal full block, stair or top slab has a collision top of exactly {@code 1.0}. Farmland,
 * dirt paths and soul sand are slightly lower but players stand on them normally. A bottom slab,
 * carpet or closed bottom trapdoor is below {@link #MIN_TOP} and its real feet cell is the plate
 * cell itself. Walls and fences are {@code 1.5} tall and closed doors are {@code 2.0} tall: their
 * collision reaches into the candidate cell, so the cell above them is not a floor tile even
 * though a player can balance on the very top of the post. Treating those cells as walk goals made
 * Baritone search forever for a node it can never occupy.
 */
public final class StandingSupport {
    /** Lowest collision top that still counts as a real floor for the cell above. */
    public static final double MIN_TOP = 0.8;
    /** Highest collision top that does not intrude into the cell above. */
    public static final double MAX_TOP = 1.0 + 1.0e-4;

    private StandingSupport() {
    }

    public static boolean isValidSupportTop(double top) {
        return top >= MIN_TOP && top <= MAX_TOP;
    }
}
