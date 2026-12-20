package ch.duartesantos.opengym.ble;

import static org.junit.Assert.*;
import org.junit.Test;

public final class RestWindowTest {
    private static final long SECOND = 1_000_000_000L;

    @Test public void sleepDoesNotMoveADeadlineToTheNextPacket() {
        RestWindow rest = new RestWindow("set-A", null, SECOND, 45_000);
        assertFalse(rest.expired(46 * SECOND - 1));
        assertTrue(rest.expired(46 * SECOND));
        assertTrue(rest.expired(131 * SECOND));
        assertEquals(46 * SECOND, rest.endNs);
    }

    @Test public void adjustedTimeIsRelativeToTheCommandAndTiedToTheOriginalSide() {
        RestWindow rest = new RestWindow("set-A", "L", 30 * SECOND, 45_000);
        assertTrue(rest.matches("set-A", "L"));
        assertFalse(rest.matches("set-A", "R"));
        assertFalse(rest.matches("set-B", "L"));
        assertEquals(75 * SECOND, rest.endNs);
        assertTrue(new RestWindow(null, null, SECOND, -1).expired(SECOND));
        assertFalse(new RestWindow(null, null, SECOND, null).expired(200 * SECOND));
    }
}
