package sleepy.autobuilder.autobuild.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class StandingSupportTest {
    @Test
    void rejectsLowPlatesThatAreTheirOwnFeetCell() {
        assertFalse(StandingSupport.isValidSupportTop(0.125)); // carpet / snow layer
        assertFalse(StandingSupport.isValidSupportTop(0.1875)); // closed bottom trapdoor
        assertFalse(StandingSupport.isValidSupportTop(0.5)); // bottom slab
        assertFalse(StandingSupport.isValidSupportTop(0.5625)); // bed
    }

    @Test
    void acceptsRealFloorTops() {
        assertTrue(StandingSupport.isValidSupportTop(0.8));
        assertTrue(StandingSupport.isValidSupportTop(0.875)); // soul sand / chest lid
        assertTrue(StandingSupport.isValidSupportTop(0.9375)); // farmland / dirt path
        assertTrue(StandingSupport.isValidSupportTop(1.0)); // full block, stair, top slab
        assertTrue(StandingSupport.isValidSupportTop(StandingSupport.MAX_TOP));
    }

    @Test
    void rejectsSupportsThatIntrudeIntoTheFeetCell() {
        assertFalse(StandingSupport.isValidSupportTop(1.0002));
        assertFalse(StandingSupport.isValidSupportTop(1.5)); // wall / fence post
        assertFalse(StandingSupport.isValidSupportTop(2.0)); // closed door
        assertFalse(StandingSupport.isValidSupportTop(16.0));
    }
}
