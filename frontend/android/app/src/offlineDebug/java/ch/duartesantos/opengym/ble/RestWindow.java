package ch.duartesantos.opengym.ble;

import java.util.Objects;

/** Android elapsed time continues during sleep, even when the page's rest timer is suspended. */
final class RestWindow {
    final String setId, side;
    final long endNs;

    RestWindow(String setId, String side, long nowNs, Integer remainingMs) {
        this.setId = setId;
        this.side = side;
        endNs = remainingMs == null ? Long.MAX_VALUE : nowNs + Math.max(0, remainingMs) * 1_000_000L;
    }

    boolean matches(String id, String limb) {
        return Objects.equals(setId, id) && Objects.equals(side, limb);
    }

    boolean expired(long ns) { return ns >= endNs; }
}
